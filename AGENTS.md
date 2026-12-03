# Vernac build environment

- Use JDK 25 and Maven 3.9.x for repository-wide builds and IntelliJ plugin work.
  Release CI pins Maven 3.9.16. Verify the JVM Maven actually uses with `mvn -v`.
- Compiler, runtime and generated applications target Java 21. JDK 21 is also
  supported for focused builds that exclude `vernac-intellij`, for example
  `mvn -pl vernac-compiler -am test`. Use JDK 21 for explicit compatibility
  checks, such as the CLI/module consumer workflow or the Windows CLI smoke test.
- The IntelliJ plugin targets Java 25. Keep generated application and core
  bytecode at Java 21 when building the repository on JDK 25.
- See [CONTRIBUTING.md](CONTRIBUTING.md) for verification and integration-test setup.
