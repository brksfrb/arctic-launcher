//! Memorable join names: `frost-wolf-42.arcticlauncher.com`.

pub const DOMAIN: &str = "arcticlauncher.com";

/// Names the site and its services use (or may one day): never handed out, alone or as a prefix.
const RESERVED: &[&str] = &[
    "www", "api", "cdn", "status", "play", "docs", "admin", "auth", "mail", "static",
];

const FIRST: &[&str] = &[
    "amber", "arctic", "azure", "brave", "bright", "calm", "clever", "cobalt", "cosmic", "crisp",
    "crystal", "dawn", "deep", "dusky", "ember", "fancy", "frost", "gentle", "glacial", "golden",
    "happy", "hidden", "icy", "jade", "jolly", "lively", "lucky", "lunar", "mellow", "misty",
    "mossy", "nimble", "noble", "north", "polar", "quick", "quiet", "rapid", "royal", "rustic",
    "silent", "silver", "snowy", "solar", "stormy", "sunny", "swift", "velvet", "vivid", "wild",
    "winter", "witty",
];

const SECOND: &[&str] = &[
    "aurora", "badger", "bear", "beacon", "birch", "canyon", "cedar", "comet", "cove", "crane",
    "creek", "drift", "eagle", "falcon", "fern", "fjord", "forest", "fox", "glacier", "grove",
    "harbor", "hare", "hawk", "heron", "island", "lake", "lantern", "lynx", "maple", "marten",
    "meadow", "moose", "orca", "otter", "owl", "panda", "peak", "pine", "puffin", "raven", "reef",
    "ridge", "river", "seal", "spruce", "summit", "tiger", "tundra", "valley", "walrus", "willow",
    "wolf",
];

/// A new join name that is neither reserved nor one of `taken` (whole names).
pub fn generate(taken: &[&str]) -> String {
    loop {
        let bytes = *uuid::Uuid::new_v4().as_bytes();
        let name = from_bytes([bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5]]);
        if !taken.contains(&name.as_str()) {
            return name;
        }
    }
}

fn from_bytes(b: [u8; 6]) -> String {
    let pick = |hi: u8, lo: u8, n: usize| usize::from(u16::from_be_bytes([hi, lo])) % n;
    let label = format!(
        "{}-{}-{:02}",
        FIRST[pick(b[0], b[1], FIRST.len())],
        SECOND[pick(b[2], b[3], SECOND.len())],
        10 + pick(b[4], b[5], 90)
    );
    format!("{label}.{DOMAIN}")
}

/// Whether `label` (the part before the domain) is kept for Arctic itself.
pub fn is_reserved(label: &str) -> bool {
    let label = label.to_ascii_lowercase();
    RESERVED.contains(&label.split('-').next().unwrap_or_default())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_have_two_words_and_two_digits() {
        for _ in 0..2000 {
            let name = generate(&[]);
            let label = name.strip_suffix(".arcticlauncher.com").unwrap();
            let parts: Vec<&str> = label.split('-').collect();
            assert_eq!(parts.len(), 3, "{name}");
            assert!(
                parts[..2]
                    .iter()
                    .all(|w| w.len() >= 3 && w.bytes().all(|b| b.is_ascii_lowercase()))
            );
            assert!(parts[2].len() == 2 && parts[2].bytes().all(|b| b.is_ascii_digit()));
            assert!(!is_reserved(label), "{name}");
        }
    }

    #[test]
    fn no_word_is_reserved() {
        for word in FIRST.iter().chain(SECOND) {
            assert!(!RESERVED.contains(word), "{word}");
        }
        for name in ["www", "api", "API", "play-wolf-12", "mail", "static-x"] {
            assert!(is_reserved(name), "{name}");
        }
        assert!(!is_reserved("frost-play-12"));
        assert!(!is_reserved("playful-fox-12"));
    }

    #[test]
    fn every_byte_pattern_makes_a_name() {
        for b in 0..=u8::MAX {
            assert!(from_bytes([b; 6]).ends_with(DOMAIN));
        }
    }
}
