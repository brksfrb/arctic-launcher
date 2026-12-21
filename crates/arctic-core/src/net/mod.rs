//! HTTP helpers and the parallel, checksum-verified downloader.

mod download;
mod download_transport;
pub(crate) mod locked_file;
pub mod offline;
pub(crate) mod releases;
mod resolver;
pub(crate) mod retry;
mod sysproxy;

pub use download::{Compressed, DownloadJob, download_all, set_gentle, sha1_file};
pub(crate) use download::{
    DownloadAlternates, Policy, body_timeout, download_all_with_alternates,
    download_all_with_replacements, download_before, download_single, fetch_text, forge_mirror_url,
    is_not_found, part_path,
};

use std::sync::{Arc, PoisonError, RwLock};
use std::time::{Duration, Instant};

use serde::de::DeserializeOwned;

use crate::Result;

/// Upper bound for JSON documents we parse (manifests are well below this).
const MAX_JSON_BYTES: u64 = 64 * 1024 * 1024;
/// Per-phase limits instead of one global timeout, so big downloads on slow
/// connections are not cut off while a dead connection is still noticed.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const RESPONSE_TIMEOUT: Duration = Duration::from_secs(20);
/// Body limit for API/JSON calls (file downloads compute their own).
const BODY_TIMEOUT: Duration = Duration::from_secs(60);

static ROUTE: RwLock<Option<Arc<Route>>> = RwLock::new(None);

/// A pair of agents with the same proxy and TLS setup: the normal one, and one that only uses
/// IPv4 addresses (the fallback when a host's IPv6 path resets connections).
#[derive(Clone)]
pub(crate) struct Pair {
    pub any: ureq::Agent,
    pub ipv4: ureq::Agent,
}

impl Pair {
    fn build(proxy: Option<ureq::Proxy>) -> Self {
        Self {
            any: build_agent(proxy.clone()),
            ipv4: build_agent_with(proxy, resolver::Ipv4Only::default()),
        }
    }
}

/// How requests leave this machine: the proxy in use (and where it came from), plus a direct pair
/// for hosts the OS proxy settings say to skip it for.
pub(crate) struct Route {
    main: Pair,
    source: Option<sysproxy::ProxySource>,
    system: Option<sysproxy::SystemProxy>,
    direct: Option<Pair>,
}

impl Route {
    pub(crate) fn new(
        proxy: Option<(sysproxy::ProxySource, ureq::Proxy)>,
        system: Option<sysproxy::SystemProxy>,
    ) -> Self {
        let source = proxy.as_ref().map(|(s, _)| *s);
        let system = system.filter(|_| source == Some(sysproxy::ProxySource::System));
        Self {
            main: Pair::build(proxy.map(|(_, p)| p)),
            direct: system.is_some().then(|| Pair::build(None)),
            source,
            system,
        }
    }

    /// Whether `host` skips the OS proxy (its "do not use a proxy for" list).
    fn bypassed(&self, host: &str) -> bool {
        self.system.as_ref().is_some_and(|s| s.bypasses(host))
    }

    pub(crate) fn pair_for(&self, host: &str) -> &Pair {
        match &self.direct {
            Some(direct) if self.bypassed(host) => direct,
            _ => &self.main,
        }
    }

    /// The kind of proxy a request to `host` goes through, if any.
    pub(crate) fn proxy_for(&self, host: &str) -> Option<sysproxy::ProxySource> {
        self.source.filter(|_| !self.bypassed(host))
    }
}

/// The route when the launcher has no proxy of its own: the environment, then the OS setting.
fn default_route() -> Route {
    let mut system = None;
    let chosen = sysproxy::choose(None, ureq::Proxy::try_from_env(), || {
        system = sysproxy::detect();
        system
            .as_ref()
            .and_then(|s| match ureq::Proxy::new(&s.url) {
                Ok(p) => Some(p),
                Err(_) => {
                    log::warn!(
                        "ignoring the system proxy {}: not a usable proxy address",
                        sysproxy::redact_proxy(&s.url)
                    );
                    None
                }
            })
    });
    if let Some((source, proxy)) = &chosen {
        let address = match (source, &system) {
            (sysproxy::ProxySource::System, Some(s)) => sysproxy::redact_proxy(&s.url),
            _ => format!("{}:{}", proxy.host(), proxy.port()),
        };
        log::info!("using the {} proxy {address}", source.label());
    }
    Route::new(chosen, system)
}

pub(crate) fn route() -> Arc<Route> {
    if let Some(route) = ROUTE
        .read()
        .unwrap_or_else(PoisonError::into_inner)
        .as_ref()
    {
        return route.clone();
    }
    let mut slot = ROUTE.write().unwrap_or_else(PoisonError::into_inner);
    slot.get_or_insert_with(|| Arc::new(default_route()))
        .clone()
}

/// Shared agent so connections are pooled across the whole app (cheap to
/// clone; clones share the pool). Goes through the proxy set with
/// [`set_proxy`].
pub fn agent() -> ureq::Agent {
    route().main.any.clone()
}

/// Keep the addresses hosts had when they were last found in `file`, so a launcher whose DNS
/// stops working (and whose DNS-over-HTTPS lookups are blocked too) still reaches them.
pub fn set_dns_memory(file: std::path::PathBuf) {
    resolver::set_memory_file(file);
}

/// Route all launcher traffic through `proxy` (or directly with `None`).
/// Invalid proxy settings are refused rather than silently ignored, so
/// traffic never goes direct when a proxy was asked for.
pub fn set_proxy(proxy: Option<&crate::proxy::ProxySettings>) -> Result<()> {
    let built = proxy.map(to_ureq_proxy).transpose();
    let route = match &built {
        Ok(Some(p)) => Route::new(Some((sysproxy::ProxySource::Arctic, p.clone())), None),
        // The launcher's proxy is off: the environment, then the OS setting, as at start-up.
        Ok(None) => default_route(),
        // Unusable settings: send everything to a closed port so requests
        // fail visibly instead of going around the proxy.
        Err(_) => Route::new(
            ureq::Proxy::new(BLOCKED_PROXY)
                .ok()
                .map(|p| (sysproxy::ProxySource::Arctic, p)),
            None,
        ),
    };
    *ROUTE.write().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(route));
    built.map(|_| ())
}

/// Where traffic goes when a proxy was asked for but can't be used.
const BLOCKED_PROXY: &str = "socks5h://127.0.0.1:9";

/// Check that a proxy works: reach Mojang's services through it. Any HTTP
/// answer counts (the proxy connected), only connection errors fail.
pub fn test_proxy(proxy: &crate::proxy::ProxySettings) -> Result<()> {
    proxy.validate().map_err(crate::Error::Other)?;
    let agent = build_agent(Some(to_ureq_proxy(proxy)?));
    match agent.get("https://api.minecraftservices.com/").call() {
        Ok(_) | Err(ureq::Error::StatusCode(_)) => Ok(()),
        Err(e) => Err(e.into()),
    }
}

fn to_ureq_proxy(proxy: &crate::proxy::ProxySettings) -> Result<ureq::Proxy> {
    proxy.validate().map_err(crate::Error::Other)?;
    ureq::Proxy::new(&proxy.url()).map_err(|e| crate::Error::Other(format!("proxy: {e}")))
}

/// Uses the OS certificate store (not bundled roots) so machines behind
/// corporate proxies or antivirus HTTPS scanning still work.
fn build_agent(proxy: Option<ureq::Proxy>) -> ureq::Agent {
    build_agent_with(proxy, resolver::FallbackResolver::default())
}

fn build_agent_with(
    proxy: Option<ureq::Proxy>,
    names: impl ureq::unversioned::resolver::Resolver,
) -> ureq::Agent {
    let tls = ureq::tls::TlsConfig::builder()
        .root_certs(ureq::tls::RootCerts::PlatformVerifier)
        .build();
    // ureq keeps only 3 idle connections per host by default, which made
    // most parallel downloads redo a TLS handshake. Keep one per worker.
    let config = ureq::Agent::config_builder()
        .tls_config(tls)
        // Always explicit: the route decides between Arctic, environment and OS proxies.
        .proxy(proxy)
        .max_idle_connections(download::WORKERS * 2)
        .max_idle_connections_per_host(download::WORKERS)
        .timeout_connect(Some(CONNECT_TIMEOUT))
        .timeout_recv_response(Some(RESPONSE_TIMEOUT))
        .timeout_recv_body(Some(BODY_TIMEOUT))
        .user_agent(format!("{}/{}", crate::LAUNCHER_BRAND, crate::APP_VERSION))
        .build();
    use ureq::unversioned::transport::{Connector, DefaultConnector};
    // Names the system cannot find are looked up over HTTPS instead (see `resolver`).
    ureq::Agent::with_parts(
        config,
        DefaultConnector::default().chain(download_transport::DownloadIdleConnector),
        names,
    )
}

/// GET a URL and deserialize its JSON body.
pub fn get_json<T: DeserializeOwned>(url: &str) -> Result<T> {
    get_json_step(url, retry::METADATA)
}

/// [`get_json`] naming what it is for in errors and logs, retrying path failures (see [`retry`]).
pub(crate) fn get_json_step<T: DeserializeOwned>(url: &str, step: retry::Step) -> Result<T> {
    retry::run(step, url, |agent| {
        let mut resp = agent.get(url).call()?;
        read_json(resp.body_mut())
    })
}

/// Try the official equivalent when a Java runtime document cannot be read.
pub(crate) fn get_mojang_json<T: DeserializeOwned>(url: &str) -> Result<T> {
    let fetch = |url: &str| {
        download::with_download_idle(|| get_json(url))
            .map_err(|e| download::metadata_error(url, e))
            .inspect_err(|e| log::warn!("{e}"))
    };
    fetch(url).or_else(|primary| {
        let Some(alternate) = download::mojang_alternate(url) else {
            return Err(primary);
        };
        fetch(&alternate).map_err(|_| primary)
    })
}

pub(crate) fn time_remaining(deadline: Instant) -> Result<Duration> {
    deadline
        .checked_duration_since(Instant::now())
        .ok_or_else(|| crate::Error::Other("background download timed out".into()))
}

pub(crate) fn get_json_before<T: DeserializeOwned>(url: &str, deadline: Instant) -> Result<T> {
    let mut resp = get_with_deadline(url, Some(deadline))?;
    read_json_any_status(&mut resp)
}

pub(crate) fn get_with_deadline(
    url: &str,
    deadline: Option<Instant>,
) -> Result<ureq::http::Response<ureq::Body>> {
    let request = agent().get(url);
    let response = if let Some(deadline) = deadline {
        request
            .config()
            .timeout_global(Some(time_remaining(deadline)?))
            .build()
            .call()
    } else {
        request.call()
    };
    Ok(response?)
}

/// Read a JSON body regardless of HTTP status (used by OAuth/Xbox endpoints
/// that return structured errors with 4xx codes).
pub(crate) fn read_json_any_status<T: DeserializeOwned>(
    resp: &mut ureq::http::Response<ureq::Body>,
) -> Result<T> {
    Ok(read_json(resp.body_mut())?)
}

fn read_json<T: DeserializeOwned>(body: &mut ureq::Body) -> std::result::Result<T, ureq::Error> {
    body.with_config().limit(MAX_JSON_BYTES).read_json()
}
