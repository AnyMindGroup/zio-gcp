# zio-gcp — Agent Context

## Build Tool

This project is built using [SBT](https://www.scala-sbt.org/).

## Compiling

To compile the project, run the following command:

```sh
sbt compile
```

The build downloads the pinned code generator from GitHub Releases using sbt's built-in I/O utilities, verifies its SHA-256, and caches it under `~/.cache/gcp-codegen/`.
