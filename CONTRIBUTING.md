# Contributing

Use a feature branch and a pull request for changes. Keep commits focused and include a regression test when fixing a bug. Follow the pinned build toolchain in the build guide; do not upgrade GTNH APIs casually.

Do not add Minecraft or third-party mod binaries (except the pinned Gradle wrapper), real replay archives, rendered footage, private session logs, save files, or authentication material. Use synthetic fixtures for tests. Preserve upstream notices. Public source availability does not itself grant a new license for project-original code.

A passing CI run does not establish that a change works inside a running GTNH client. Report the scope and limitations of local tests and perform the documented client canary for runtime-sensitive changes.

## Releasing

1. Confirm the intended version in the source build scripts, package script and mod metadata. Update version-dependent tests and documentation with any version change.
2. Merge the reviewed changes to `main` and wait for green CI. That run must package and verify the distributable assets without publishing.
3. On the verified main commit, create a stable tag that exactly matches the source version, then push that tag. For the current baseline, the tag would be `v1.0.4` (substitute the actual release version when it changes).

   ```sh
   git switch main
   git pull --ff-only
   git tag -a v1.0.4 -m "GTNH Chronicle Director 1.0.4"
   git push origin v1.0.4
   ```

4. The tag-triggered workflow revalidates the version, builds, tests and packages from that commit, verifies SHA-256 checksums and publishes the GitHub Release with generated notes. Normal pushes, PRs and manual workflow runs do not publish. Do not reuse/move an existing release tag or overwrite published assets. Fix failures on a new reviewed version. Runtime-sensitive changes still need the documented real-client canary.

Keep real replay reports, camera plans, screenshots, and receipts outside the clone (for example under the private game instance's Director output directory). Never put them in tracked examples or test fixtures.

The source and Windows ZIP files contain a generated SHA256SUMS.txt for that exact archive. The repository does not track an obsolete archive checksum manifest; every publication regenerates it.
