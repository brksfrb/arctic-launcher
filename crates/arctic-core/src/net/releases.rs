//! Public GitHub release listings, served from the Arctic cache when available.

use std::time::Duration;

use serde::de::DeserializeOwned;
use ureq::{Agent, RequestBuilder, typestate::WithoutBody};

use crate::{Error, Result};

const GITHUB_API: &str = "https://api.github.com";
const PROXY_TIMEOUT: Duration = Duration::from_secs(3);

/// Fetch a GitHub releases list for a repository supported by the Arctic server.
pub(crate) fn fetch<T: DeserializeOwned>(repo: &str, per_page: u32) -> Result<Vec<T>> {
    // Release metadata drives self-updates, so use the fixed HTTPS endpoint.
    fetch_from(
        &super::agent(),
        crate::cosmetics::DEFAULT_URL,
        GITHUB_API,
        repo,
        per_page,
    )
}

fn fetch_from<T: DeserializeOwned>(
    agent: &Agent,
    arctic_base: &str,
    github_base: &str,
    repo: &str,
    per_page: u32,
) -> Result<Vec<T>> {
    let proxy = agent
        .get(format!(
            "{arctic_base}/v1/launcher/releases?repo={repo}&per_page={per_page}"
        ))
        .config()
        .timeout_global(Some(PROXY_TIMEOUT))
        .max_redirects(0)
        .max_redirects_will_error(false)
        .build();
    if let Ok(releases) = get_list(proxy) {
        return Ok(releases);
    }

    let github = agent.get(format!(
        "{github_base}/repos/{repo}/releases?per_page={per_page}"
    ));
    get_list(github).map_err(|github_error| {
        if matches!(github_error, ureq::Error::StatusCode(403 | 429)) {
            Error::Other("GitHub is rate limiting your network, try again later".into())
        } else {
            super::download::request_error(github_error)
        }
    })
}

fn get_list<T: DeserializeOwned>(
    request: RequestBuilder<WithoutBody>,
) -> std::result::Result<Vec<T>, ureq::Error> {
    let mut response = request.call()?;
    if !response.status().is_success() {
        return Err(ureq::Error::StatusCode(response.status().as_u16()));
    }
    super::read_json(response.body_mut())
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use serde::Deserialize;
    use std::io::{BufRead, BufReader, ErrorKind, Write};
    use std::net::TcpListener;
    use std::thread;
    use std::time::Instant;

    const REPO: &str = crate::update::GITHUB_REPO;
    const PAGE_SIZE: u32 = 20;
    const PROXY_BODY: &str = r#"[{"tag_name":"v0.8.0"}]"#;
    const GITHUB_BODY: &str = r#"[{"tag_name":"v0.7.0"}]"#;

    #[derive(Debug, Deserialize)]
    struct Release {
        tag_name: String,
    }

    pub(crate) fn proxy_listing<T: DeserializeOwned>(
        repo: &str,
        per_page: u32,
        body: &str,
    ) -> Vec<T> {
        local_listing(repo, per_page, (200, body), None).unwrap()
    }

    fn local_listing<T: DeserializeOwned>(
        repo: &str,
        per_page: u32,
        proxy: (u16, &str),
        github: Option<(u16, &str)>,
    ) -> Result<Vec<T>> {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let replies = [
            (
                format!("/v1/launcher/releases?repo={repo}&per_page={per_page}"),
                Some(proxy),
            ),
            (
                format!("/repos/{repo}/releases?per_page={per_page}"),
                github,
            ),
        ];

        thread::scope(|scope| {
            let server = scope.spawn(move || {
                for (path, reply) in replies {
                    let Some((status, body)) = reply else { continue };
                    let deadline = Instant::now() + Duration::from_secs(5);
                    let (mut stream, _) = loop {
                        match listener.accept() {
                            Ok(connection) => break connection,
                            Err(err)
                                if err.kind() == ErrorKind::WouldBlock && Instant::now() < deadline =>
                            {
                                thread::sleep(Duration::from_millis(5));
                            }
                            Err(err) => panic!("no request for {path}: {err}"),
                        }
                    };
                    stream.set_nonblocking(false).unwrap();
                    stream
                        .set_read_timeout(Some(Duration::from_secs(5)))
                        .unwrap();
                    let mut lines = BufReader::new(&mut stream).lines();
                    assert_eq!(lines.next().unwrap().unwrap(), format!("GET {path} HTTP/1.1"));
                    for line in lines {
                        if line.unwrap().is_empty() {
                            break;
                        }
                    }
                    write!(
                        stream,
                        "HTTP/1.1 {status} Test\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    )
                    .unwrap();
                }
            });
            let agent = Agent::config_builder().proxy(None).build().new_agent();
            let releases = fetch_from(&agent, &base, &base, repo, per_page);
            server.join().unwrap();
            releases
        })
    }

    #[test]
    fn arctic_listing_is_used_when_available() {
        let releases: Vec<Release> = proxy_listing(REPO, PAGE_SIZE, PROXY_BODY);
        assert_eq!(releases[0].tag_name, "v0.8.0");
        assert!(proxy_listing::<Release>(REPO, PAGE_SIZE, "[]").is_empty());
    }

    #[test]
    fn proxy_status_and_invalid_json_fall_back_to_github() {
        for proxy in [
            (300, PROXY_BODY),
            (403, ""),
            (503, ""),
            (200, "{}"),
            (200, "[{}]"),
        ] {
            let releases: Vec<Release> =
                local_listing(REPO, PAGE_SIZE, proxy, Some((200, GITHUB_BODY))).unwrap();
            assert_eq!(releases[0].tag_name, "v0.7.0");
        }
    }

    #[test]
    fn github_rate_limit_status_gets_a_friendly_error() {
        for github in [403, 429] {
            let error = local_listing::<Release>(REPO, PAGE_SIZE, (503, ""), Some((github, "")))
                .unwrap_err();
            assert_eq!(
                error.to_string(),
                "GitHub is rate limiting your network, try again later"
            );
        }
    }

    #[test]
    fn other_failures_keep_the_github_error() {
        for (proxy, github) in [(503, 404), (403, 404), (429, 500)] {
            let error = local_listing::<Release>(REPO, PAGE_SIZE, (proxy, ""), Some((github, "")))
                .unwrap_err();
            assert_eq!(
                error.to_string(),
                format!("network error: http status: {github}")
            );
        }
    }
}
