# Reviewing a Link source release

Use a fresh, complete clone of the repository intended for publication. Work
offline for the file checks. Keep review reports private and outside the
checkout. A changed screenshot, fixture or commit can invalidate the review.

## Check the candidate

1. Confirm the repository owner, visibility, branches, tags and commit authors.
   Inspect every reachable commit, including deleted files. Review annotated
   tag messages, commit trailers, filenames and links. If a sensitive file
   existed in an earlier revision, deleting it at the tip is insufficient.
   Revoke exposed credentials and follow the [security policy](../SECURITY.md).
2. Check for local configuration, private hostnames, real addresses, phone
   numbers, email, personal prompts, recorded audio, message bodies, traffic
   captures, service accounts and signing material. Review encoded certificates,
   QR codes and binary metadata as well as visible text. Match sample contacts,
   numbers and conversations to test sources. Never call or message examples.
3. Inspect the repository’s issues, pull requests, releases, downloads,
   workflows, artifacts, packages, wiki and other content that would become
   visible. Check organization attribution and private reporting options.
4. Verify the [notices](../NOTICE.md) against upstream releases and check the
   [license inventory](license-inventory.md). Review each changed asset before
   updating its individual digest in [the manifest](../tests/reviewed-assets.sha256).
   The manifest pins reviewed binaries, license texts and imported Whombat
   test data. Review artwork visually and inspect archive entries before
   accepting replacements.

## Run offline checks

From the repository root, use Python 3, Git and Gitleaks 8. Run these on the
exact commit you intend to publish.

```sh
git status --short
git fsck --full
python3 -m unittest discover -s tests -v
gitleaks git --redact=100 --log-opts="--all" .
```

The Python checks read tracked paths and their working copies. Use a clean
checkout. They flag unreviewed binaries, sensitive filenames and private key
markers. Gitleaks can also flag synthetic API tokens in protocol tests.
Investigate each finding privately. Check where the value comes from and
whether it could work outside the test. Avoid blanket exclusions for tests.
Neither automated check can establish ownership or rule out personal data.

Repeat the review after changes and compare the final tree with the reviewed
tree. Review compiled apps and server bundles separately before distributing
them.
