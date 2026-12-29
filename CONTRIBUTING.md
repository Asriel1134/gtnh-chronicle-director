# Contributing

Use a feature branch and a pull request for changes. Keep commits focused and include a regression test when fixing a bug. Follow the pinned build toolchain in the build guide; do not upgrade GTNH APIs casually.

Do not add Minecraft or third-party mod binaries (except the pinned Gradle wrapper), real replay archives, rendered footage, private session logs, save files, or authentication material. Use synthetic fixtures for tests. Preserve upstream notices. Public source availability does not itself grant a new license for project-original code.

A passing CI run does not establish that a change works inside a running GTNH client. Report the scope and limitations of local tests and perform the documented client canary for runtime-sensitive changes.
