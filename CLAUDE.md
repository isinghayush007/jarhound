# JarHound

Build: `mvn --batch-mode --no-transfer-progress verify`

## Modules

- `common` holds code that at least two modules need, one package per topic. Code for one server or for the host stays in its own module.

## Code style

- Java 21, blocking code. Virtual threads where work runs in parallel. No Reactor types in our own code.
- Smallest thing that meets the brief: no interface with one implementation, no options nobody asked for.
- Records for data. Streams and functional interfaces rather than `for` loops where they stay readable.
- A function with complex logic starts with a short comment that says what it does; a function that explains itself gets none. Inside a function, comments explain why. Durations in config are plain milliseconds, such as `2000`.
- Tests: JUnit 5 and AssertJ. Each test should fail if the behaviour it names breaks.
- README text in plain, simple English.