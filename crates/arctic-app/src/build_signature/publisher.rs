//! Trusted-publisher rules for the Windows build-signature check, kept free of
//! Win32 types so they are unit-tested on every platform. `windows.rs` feeds in
//! the primary signer's verified chain: the leaf's DER-encoded subject name and
//! the SHA-256 fingerprint of every certificate (index 0 = leaf, then issuers).
//! Callers must only use this after WinVerifyTrust succeeded.

pub(super) type Fingerprint = [u8; 32];

// DER-encoded subject from the v0.6.6 signer. See CERTUM.md for renewal instructions.
const CERTUM_SUBJECT: &[u8] = &[
    0x30, 0x6b, 0x31, 0x0b, 0x30, 0x09, 0x06, 0x03, 0x55, 0x04, 0x06, 0x13, 0x02, 0x54, 0x52, 0x31,
    0x0f, 0x30, 0x0d, 0x06, 0x03, 0x55, 0x04, 0x07, 0x0c, 0x06, 0x53, 0x61, 0x6d, 0x73, 0x75, 0x6e,
    0x31, 0x1e, 0x30, 0x1c, 0x06, 0x03, 0x55, 0x04, 0x0a, 0x0c, 0x15, 0x4f, 0x70, 0x65, 0x6e, 0x20,
    0x53, 0x6f, 0x75, 0x72, 0x63, 0x65, 0x20, 0x44, 0x65, 0x76, 0x65, 0x6c, 0x6f, 0x70, 0x65, 0x72,
    0x31, 0x2b, 0x30, 0x29, 0x06, 0x03, 0x55, 0x04, 0x03, 0x0c, 0x22, 0x4f, 0x70, 0x65, 0x6e, 0x20,
    0x53, 0x6f, 0x75, 0x72, 0x63, 0x65, 0x20, 0x44, 0x65, 0x76, 0x65, 0x6c, 0x6f, 0x70, 0x65, 0x72,
    0x20, 0x4c, 0x65, 0x79, 0x6c, 0x61, 0x20, 0x42, 0x61, 0x72, 0x6c, 0x61, 0x6b,
];
// SHA-256 fingerprint of the Certum Code Signing 2021 CA certificate.
const CERTUM_ISSUER_SHA256: Fingerprint = [
    0x5a, 0xc8, 0x2c, 0xbe, 0x9f, 0x28, 0x35, 0x1e, 0x85, 0xd5, 0x26, 0x22, 0x93, 0xbc, 0xfc, 0x8b,
    0xac, 0xab, 0xea, 0xd1, 0x29, 0x4f, 0x24, 0x8c, 0x1d, 0xf1, 0x7f, 0x81, 0xce, 0x5a, 0xc3, 0xce,
];

// Azure Artifact Signing (Microsoft Public Trust) publisher.
const AZURE_PUBLISHER: &str = "Flash Hosting LLC"; // i18n-ignore: certificate subject, never shown
// SHA-256 of "Microsoft Identity Verification Root Certificate Authority 2020"
// (self-signed, valid to 2045).
const MS_IDENTITY_ROOT_2020_SHA256: Fingerprint = [
    0x53, 0x67, 0xf2, 0x0c, 0x7a, 0xde, 0x0e, 0x2b, 0xca, 0x79, 0x09, 0x15, 0x05, 0x6d, 0x08, 0x6b,
    0x72, 0x0c, 0x33, 0xc1, 0xfa, 0x2a, 0x26, 0x61, 0xac, 0xf7, 0x87, 0xe3, 0x29, 0x2e, 0x12, 0x70,
];
// SHA-256 of "Microsoft ID Verified Code Signing PCA 2021", which the root signs.
const MS_ID_VERIFIED_CS_PCA_2021_SHA256: Fingerprint = [
    0x3d, 0x29, 0x79, 0x8c, 0xc5, 0xd3, 0xf0, 0x64, 0x4a, 0x7e, 0x0d, 0xc9, 0xcb, 0x1c, 0xad, 0xe5,
    0x23, 0xea, 0x5e, 0xc8, 0x3b, 0x33, 0x51, 0x09, 0xb6, 0x05, 0xbf, 0xea, 0xa7, 0xd5, 0xf5, 0xc1,
];

const OID_COMMON_NAME: &[u8] = &[0x55, 0x04, 0x03];
const OID_ORGANIZATION: &[u8] = &[0x55, 0x04, 0x0a];

/// True if the verified chain belongs to one of the trusted publishers.
pub(super) fn is_trusted_publisher(leaf_subject: &[u8], chain: &[Fingerprint]) -> bool {
    is_certum(leaf_subject, chain) || is_azure_artifact_signing(leaf_subject, chain)
}

// Pinned subject plus the immediate issuer's fingerprint.
fn is_certum(leaf_subject: &[u8], chain: &[Fingerprint]) -> bool {
    leaf_subject == CERTUM_SUBJECT && chain.get(1) == Some(&CERTUM_ISSUER_SHA256)
}

// Azure Artifact Signing leaf certificates live 72 hours and are reissued daily
// by rotating "Microsoft ID Verified CS EOC/AOC CA nn" issuing CAs, so neither
// the leaf nor chain index 1 can be pinned. Trust instead requires:
//  1. the leaf subject has exactly one O and exactly one CN, both exactly
//     "Flash Hosting LLC" (decoded values, no substring or case folding); and
//  2. a Microsoft-controlled anchor above the leaf: the Microsoft Identity
//     Verification Root CA 2020, or the PCA 2021 that it signs (accepted in case
//     the provider's chain omits the self-signed root; a PCA is only ever
//     issued by that root, so it implies the same trust).
// Anchors are pinned by fingerprint, so another CA cannot issue an accepted
// "Flash Hosting LLC" certificate, and Microsoft verifies each customer's
// identity before issuing, so no other Artifact Signing customer can obtain this
// O/CN. Issuing CAs may rotate freely. The profile EKU (1.3.6.1.4.1.311.97.*) and
// the remaining subject fields are not pinned because they are unknown until the
// first Azure-signed build is inspected; see CERTUM.md.
fn is_azure_artifact_signing(leaf_subject: &[u8], chain: &[Fingerprint]) -> bool {
    let anchored = chain
        .iter()
        .skip(1)
        .any(|f| f == &MS_IDENTITY_ROOT_2020_SHA256 || f == &MS_ID_VERIFIED_CS_PCA_2021_SHA256);
    anchored
        && match (
            single_attribute(leaf_subject, OID_ORGANIZATION),
            single_attribute(leaf_subject, OID_COMMON_NAME),
        ) {
            (Some(o), Some(cn)) => o == AZURE_PUBLISHER && cn == AZURE_PUBLISHER,
            _ => false,
        }
}

/// Decoded value of the only attribute with `oid` in a DER X.501 Name. `None` if
/// the name is malformed, the attribute is absent or repeated, or its string
/// type is not one we can decode exactly.
fn single_attribute(name: &[u8], oid: &[u8]) -> Option<String> {
    let (tag, body, rest) = read_tlv(name)?;
    if tag != 0x30 || !rest.is_empty() {
        return None;
    }
    let mut found = None;
    let mut rdns = body;
    while !rdns.is_empty() {
        let (tag, set, next) = read_tlv(rdns)?;
        if tag != 0x31 {
            return None;
        }
        rdns = next;
        let mut attrs = set;
        while !attrs.is_empty() {
            let (tag, attr, next) = read_tlv(attrs)?;
            if tag != 0x30 {
                return None;
            }
            attrs = next;
            let (tag, attr_oid, value) = read_tlv(attr)?;
            if tag != 0x06 {
                return None;
            }
            let (value_tag, value, trailing) = read_tlv(value)?;
            if !trailing.is_empty() {
                return None;
            }
            if attr_oid == oid {
                if found.is_some() {
                    return None;
                }
                found = Some(decode_string(value_tag, value)?);
            }
        }
    }
    found
}

fn decode_string(tag: u8, value: &[u8]) -> Option<String> {
    match tag {
        0x0c => String::from_utf8(value.to_vec()).ok(), // UTF8String
        0x13 | 0x16 => {
            // PrintableString / IA5String are ASCII
            value
                .is_ascii()
                .then(|| String::from_utf8_lossy(value).into_owned())
        }
        0x1e => {
            // BMPString: UTF-16BE
            if !value.len().is_multiple_of(2) {
                return None;
            }
            let units: Vec<u16> = value
                .as_chunks::<2>()
                .0
                .iter()
                .map(|c| u16::from_be_bytes(*c))
                .collect();
            String::from_utf16(&units).ok()
        }
        _ => None,
    }
}

/// Reads one DER element: (tag, contents, remaining input). Single-byte tags only.
fn read_tlv(input: &[u8]) -> Option<(u8, &[u8], &[u8])> {
    let (&tag, rest) = input.split_first()?;
    if tag & 0x1f == 0x1f {
        return None;
    }
    let (&first, rest) = rest.split_first()?;
    let (len, rest) = if first < 0x80 {
        (usize::from(first), rest)
    } else {
        let n = usize::from(first & 0x7f);
        if n == 0 || n > 4 || rest.len() < n {
            return None;
        }
        let len = rest[..n]
            .iter()
            .fold(0usize, |acc, &b| (acc << 8) | usize::from(b));
        (len, &rest[n..])
    };
    if rest.len() < len {
        return None;
    }
    Some((tag, &rest[..len], &rest[len..]))
}

#[cfg(test)]
mod tests {
    use super::*;

    const OTHER_CA: Fingerprint = [0x11; 32];
    const OTHER_CA_2: Fingerprint = [0x22; 32];
    const LEAF: Fingerprint = [0x33; 32];

    fn der(tag: u8, body: &[u8]) -> Vec<u8> {
        let mut out = vec![tag];
        if body.len() < 0x80 {
            out.push(body.len() as u8);
        } else {
            out.extend([0x81, body.len() as u8]);
        }
        out.extend(body);
        out
    }

    fn attr(oid: &[u8], tag: u8, value: &[u8]) -> Vec<u8> {
        let mut body = der(0x06, oid);
        body.extend(der(tag, value));
        der(0x31, &der(0x30, &body))
    }

    fn name(attrs: &[Vec<u8>]) -> Vec<u8> {
        der(0x30, &attrs.concat())
    }

    fn subject(o: &str, cn: &str) -> Vec<u8> {
        name(&[
            attr(&[0x55, 0x04, 0x06], 0x13, b"US"),
            attr(&[0x55, 0x04, 0x08], 0x0c, b"Wyoming"),
            attr(OID_ORGANIZATION, 0x0c, o.as_bytes()),
            attr(OID_COMMON_NAME, 0x0c, cn.as_bytes()),
        ])
    }

    fn azure_chain(issuing_ca: Fingerprint) -> Vec<Fingerprint> {
        vec![
            LEAF,
            issuing_ca,
            MS_ID_VERIFIED_CS_PCA_2021_SHA256,
            MS_IDENTITY_ROOT_2020_SHA256,
        ]
    }

    #[test]
    fn certum_is_accepted() {
        let chain = [LEAF, CERTUM_ISSUER_SHA256, OTHER_CA];
        assert!(is_trusted_publisher(CERTUM_SUBJECT, &chain));
        // The Certum fixture decodes with the same parser.
        assert_eq!(
            single_attribute(CERTUM_SUBJECT, OID_ORGANIZATION).as_deref(),
            Some("Open Source Developer")
        );
    }

    #[test]
    fn certum_rejects_wrong_issuer_position_or_subject() {
        assert!(!is_trusted_publisher(CERTUM_SUBJECT, &[LEAF, OTHER_CA]));
        assert!(!is_trusted_publisher(CERTUM_SUBJECT, &[LEAF]));
        assert!(!is_trusted_publisher(
            CERTUM_SUBJECT,
            &[CERTUM_ISSUER_SHA256, LEAF]
        ));
        let other = subject("Someone Else", "Someone Else");
        assert!(!is_trusted_publisher(&other, &[LEAF, CERTUM_ISSUER_SHA256]));
    }

    #[test]
    fn azure_flash_hosting_is_accepted_with_any_issuing_ca() {
        let s = subject("Flash Hosting LLC", "Flash Hosting LLC");
        assert!(is_trusted_publisher(&s, &azure_chain(OTHER_CA)));
        assert!(is_trusted_publisher(&s, &azure_chain(OTHER_CA_2)));
    }

    #[test]
    fn azure_accepts_pca_anchor_when_root_is_absent() {
        let s = subject("Flash Hosting LLC", "Flash Hosting LLC");
        let chain = [LEAF, OTHER_CA, MS_ID_VERIFIED_CS_PCA_2021_SHA256];
        assert!(is_trusted_publisher(&s, &chain));
        let chain = [LEAF, OTHER_CA, MS_IDENTITY_ROOT_2020_SHA256];
        assert!(is_trusted_publisher(&s, &chain));
    }

    #[test]
    fn azure_accepts_other_string_encodings() {
        let utf16: Vec<u8> = "Flash Hosting LLC"
            .encode_utf16()
            .flat_map(u16::to_be_bytes)
            .collect();
        let s = name(&[
            attr(OID_ORGANIZATION, 0x13, b"Flash Hosting LLC"),
            attr(OID_COMMON_NAME, 0x1e, &utf16),
        ]);
        assert!(is_trusted_publisher(&s, &azure_chain(OTHER_CA)));
    }

    #[test]
    fn azure_rejects_lookalike_names() {
        let chain = azure_chain(OTHER_CA);
        for bad in [
            "Flash Hosting",
            "Flash Hosting LLC Inc",
            "flash hosting llc",
            "FLASH HOSTING LLC",
            "Flash Hosting LLC ",
            " Flash Hosting LLC",
            "Flash Hosting LLC.",
            "Flash  Hosting LLC",
            "Flash Hosting LLC\0",
            "",
            "Not Flash Hosting LLC",
        ] {
            assert!(!is_trusted_publisher(&subject(bad, bad), &chain), "{bad:?}");
            assert!(
                !is_trusted_publisher(&subject("Flash Hosting LLC", bad), &chain),
                "cn {bad:?}"
            );
            assert!(
                !is_trusted_publisher(&subject(bad, "Flash Hosting LLC"), &chain),
                "o {bad:?}"
            );
        }
    }

    #[test]
    fn azure_requires_both_attributes_exactly_once() {
        let chain = azure_chain(OTHER_CA);
        let o_only = name(&[attr(OID_ORGANIZATION, 0x0c, b"Flash Hosting LLC")]);
        let cn_only = name(&[attr(OID_COMMON_NAME, 0x0c, b"Flash Hosting LLC")]);
        assert!(!is_trusted_publisher(&o_only, &chain));
        assert!(!is_trusted_publisher(&cn_only, &chain));
        let duplicated = name(&[
            attr(OID_ORGANIZATION, 0x0c, b"Flash Hosting LLC"),
            attr(OID_ORGANIZATION, 0x0c, b"Other"),
            attr(OID_COMMON_NAME, 0x0c, b"Flash Hosting LLC"),
        ]);
        assert!(!is_trusted_publisher(&duplicated, &chain));
    }

    #[test]
    fn azure_rejects_malformed_or_undecodable_names() {
        let chain = azure_chain(OTHER_CA);
        let good = subject("Flash Hosting LLC", "Flash Hosting LLC");
        assert!(is_trusted_publisher(&good, &chain));
        let mut trailing = good.clone();
        trailing.push(0);
        assert!(!is_trusted_publisher(&trailing, &chain));
        assert!(!is_trusted_publisher(&good[..good.len() - 1], &chain));
        assert!(!is_trusted_publisher(&[], &chain));
        // TeletexString (0x14) is not decoded.
        let t61 = name(&[
            attr(OID_ORGANIZATION, 0x14, b"Flash Hosting LLC"),
            attr(OID_COMMON_NAME, 0x14, b"Flash Hosting LLC"),
        ]);
        assert!(!is_trusted_publisher(&t61, &chain));
        // Invalid UTF-8 and odd-length BMPString.
        let bad_utf8 = name(&[
            attr(OID_ORGANIZATION, 0x0c, &[0xff]),
            attr(OID_COMMON_NAME, 0x0c, b"Flash Hosting LLC"),
        ]);
        assert!(!is_trusted_publisher(&bad_utf8, &chain));
        let odd_bmp = name(&[
            attr(OID_ORGANIZATION, 0x1e, &[0]),
            attr(OID_COMMON_NAME, 0x0c, b"Flash Hosting LLC"),
        ]);
        assert!(!is_trusted_publisher(&odd_bmp, &chain));
    }

    #[test]
    fn flash_hosting_from_a_non_microsoft_chain_is_rejected() {
        let s = subject("Flash Hosting LLC", "Flash Hosting LLC");
        assert!(!is_trusted_publisher(&s, &[LEAF, OTHER_CA, OTHER_CA_2]));
        // Certum's CA does not vouch for the Azure name either.
        assert!(!is_trusted_publisher(&s, &[LEAF, CERTUM_ISSUER_SHA256]));
    }

    #[test]
    fn the_leaf_itself_cannot_be_the_anchor() {
        let s = subject("Flash Hosting LLC", "Flash Hosting LLC");
        assert!(!is_trusted_publisher(&s, &[MS_IDENTITY_ROOT_2020_SHA256]));
        assert!(!is_trusted_publisher(
            &s,
            &[MS_ID_VERIFIED_CS_PCA_2021_SHA256]
        ));
    }

    #[test]
    fn other_artifact_signing_customers_are_rejected() {
        let chain = azure_chain(OTHER_CA);
        for s in [
            subject("Other Corp", "Other Corp"),
            subject("Flash Hosting LLC", "Other Corp"),
            subject("Other Corp", "Flash Hosting LLC"),
        ] {
            assert!(!is_trusted_publisher(&s, &chain));
        }
    }

    #[test]
    fn empty_and_short_chains_are_rejected() {
        let s = subject("Flash Hosting LLC", "Flash Hosting LLC");
        assert!(!is_trusted_publisher(&s, &[]));
        assert!(!is_trusted_publisher(&s, &[LEAF]));
        assert!(!is_trusted_publisher(CERTUM_SUBJECT, &[]));
        assert!(!is_trusted_publisher(&[], &[]));
    }
}
