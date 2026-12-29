# Recorded source answers

These fixtures are whole, unedited responses from the public APIs, captured on 2026-12-29.
No user identifiers are present.

- `log4j-core-2.14.1-osv.json`: `POST https://api.osv.dev/v1/query` with
  `{"package":{"ecosystem":"Maven","name":"org.apache.logging.log4j:log4j-core"},"version":"2.14.1"}`
- `log4j-core-2.14.1-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/org.apache.logging.log4j%3Alog4j-core/versions/2.14.1`
- `jackson-databind-2.9.8-osv.json`: `POST https://api.osv.dev/v1/query` with
  `{"package":{"ecosystem":"Maven","name":"com.fasterxml.jackson.core:jackson-databind"},"version":"2.9.8"}`
- `jackson-databind-2.9.8-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/com.fasterxml.jackson.core%3Ajackson-databind/versions/2.9.8`
- `log4j-core-banana-osv.json`: `POST https://api.osv.dev/v1/query` with
  `{"package":{"ecosystem":"Maven","name":"org.apache.logging.log4j:log4j-core"},"version":"banana"}`
  (OSV.dev returns loosely matched entries for this version; deps.dev answers 404.)
