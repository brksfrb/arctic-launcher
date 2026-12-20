Signed by Leyla Barlak

## Windows launcher publisher pin

On Windows, the launcher verifies its own executable with Authenticode's
[WinVerifyTrust](https://learn.microsoft.com/en-us/windows/win32/api/wintrust/nf-wintrust-winverifytrust)
policy. It checks the verified primary signer's full certificate subject and the
SHA-256 fingerprint of its immediate issuing certificate in
`crates/arctic-app/src/build_signature/windows.rs`.

The signed v0.6.6 launcher supplied these values.

- Publisher subject is `C=TR, L=Samsun, O=Open Source Developer, CN=Open Source Developer Leyla Barlak`.
- Issuer is `Certum Code Signing 2021 CA` with SHA-256 fingerprint
  `5AC82CBE9F28351E85D5262293BCFC8BACABEAD1294F248C1DF17F81CE5AC3CE`.
- The leaf SHA-1 thumbprint is `1CB4E723F6E1CE921BE5C2E6CBB7B22A131B57D4`, as configured in
  `packaging/windows/sign-release.ps1`.

For annual renewal, sign a test executable with the new certificate and run
`signtool verify /pa /v` on Windows. Compare its full subject and immediate
issuer certificate with the pins above. A renewal with the same subject and
issuer certificate only needs a thumbprint update in the signing script.
If the subject changes or Certum rotates or reissues the intermediate, confirm the new values against the certificate from
SimplySign, update `PUBLISHER_SUBJECT` (DER-encoded X.500 name) and/or
`ISSUER_SHA256`, and build again before signing the next release. To export the
DER subject from the leaf PEM, use Python's
`cryptography.x509.load_pem_x509_certificate(pem).subject.public_bytes()`.
Use `openssl x509 -in issuer.pem -noout -sha256 -fingerprint` to get the issuer pin.
Launch the newly signed build on Windows and check that About and the main window
show no warning.

## Azure Artifact Signing trusted publisher

Pre-release Windows builds are signed with Azure Artifact Signing (profile
`flashhosting-public`). The launcher (`build_signature/publisher.rs`) accepts them
in addition to the Certum rule above, which is unchanged. Azure leaf certificates
are reissued daily and valid for 72 hours, and the issuing CA rotates, so neither
is pinned. A build is official when WinVerifyTrust succeeds and:

- the leaf subject has exactly one `O` and exactly one `CN`, each exactly
  `Flash Hosting LLC` (decoded value, case-sensitive, no substring match); and
- the verified chain contains, above the leaf, the SHA-256 of either
  `Microsoft Identity Verification Root Certificate Authority 2020`
  (`5367F20C7ADE0E2BCA790915056D086B720C33C1FA2A2661ACF787E3292E1270`) or
  `Microsoft ID Verified Code Signing PCA 2021`
  (`3D29798CC5D3F0644A7E0DC9CB1CADE523EA5EC83B335109B605BFEAA7D5F5C1`). The PCA is
  accepted too in case the provider's chain omits the self-signed root.

Any other Authenticode signature, `Flash Hosting LLC` from another CA, or another
Artifact Signing customer shows the red untrusted banner.

The full subject DN (C/ST/L, serialNumber) and the profile EKU
(`1.3.6.1.4.1.311.97.*`) were not available when this was written, so they are not
pinned. On the first Azure-signed beta, run `signtool verify /pa /v` and
`Get-AuthenticodeSignature` on Windows, record the leaf subject, the whole chain
(confirm the root is present) and the EKU list, and confirm About shows no
warning. If wanted, tighten the rule to the full subject and the profile EKU.
If Microsoft moves to a newer PCA or root, add its fingerprint next to the
existing ones.
