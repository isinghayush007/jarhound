# JarHound

Build: `mvn --batch-mode --no-transfer-progress verify`

## Code style

- Java 21, blocking code. Virtual threads where work runs in parallel. No Reactor types in our own code.
- Smallest thing that meets the brief: no interface with one implementation, no options nobody asked for.
- Records for data. Streams and functional interfaces rather than `for` loops where they stay readable.
- Comments explain why, not what. Durations in config are plain milliseconds, such as `2000`.
- Tests: JUnit 5 and AssertJ. Each test should fail if the behaviour it names breaks.
- README text in plain, simple English.