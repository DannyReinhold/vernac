# Vernac build environment

- Use JDK 25 and Maven 3.9.x for all Vernac builds. Release CI pins Maven
  3.9.16. Verify the JVM Maven actually uses with `mvn -v`.
- Vernac tooling, runtime, CLI scenario compilation and generated Maven
  applications target Java 25.
- See [CONTRIBUTING.md](CONTRIBUTING.md) for verification and integration-test setup.
