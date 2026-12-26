# Security policy

Security fixes are provided for the latest release. Do not open a public issue for a vulnerability and never attach
`identity.key` or an unredacted configuration. Use GitHub's private vulnerability reporting for this repository. Include the
plugin, Paper and Java versions, reproduction steps and redacted logs. You should receive an acknowledgement within
seven days. Run `anx rotate` if the key may have been exposed, or revoke the plugin on anx.run.

## Checking a release

`anx-release.json` describes the build: commit, workflow run, SHA-256 of the jar. `anx-release.sig.json` holds the Ed25519 signature of
anx.run under the text `anx-release-v1`, a line break and that file. Builds are made only by the release workflow of this repository;
GitHub confirms that to anx.run, there is no secret here. The signature is about the file. No signature can show which program is really
running on somebody's server.
