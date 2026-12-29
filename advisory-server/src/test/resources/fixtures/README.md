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

- `log4j-core-package-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/org.apache.logging.log4j%3Alog4j-core`
- `guava-package-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/com.google.guava%3Aguava`
- `postgresql-package-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/org.postgresql%3Apostgresql`
- `spring-core-package-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/org.springframework%3Aspring-core`
- `log4j-package-deps-dev.json`: `GET https://api.deps.dev/v3/systems/maven/packages/log4j%3Alog4j`
- `log4j-core-2.14.1-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 28 queries for
  `org.apache.logging.log4j:log4j-core`: `2.14.1` and every higher stable version in the default line through `2.26.1`
- `log4j-core-2.26.0-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 2 queries for
  `org.apache.logging.log4j:log4j-core`: `2.26.0` and `2.26.1`
- `log4j-core-2.26.1-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 1 query for
  `org.apache.logging.log4j:log4j-core`: `2.26.1`
- `log4j-core-3.0.0-beta3-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 1 query for
  `org.apache.logging.log4j:log4j-core`: `3.0.0-beta3`
- `guava-31.1-jre-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 55 queries for
  `com.google.guava:guava`: `31.1-jre`, every higher stable jre-line version through `33.8.0-jre`, and every higher stable android-line version
- `guava-20.0-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 112 queries for
  `com.google.guava:guava`: `20.0`, every higher stable default-line version, and every higher stable jre- and android-line version
- `postgresql-42.2.28.jre7-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 49 queries for
  `org.postgresql:postgresql`: `42.2.28.jre7`, `42.2.29.jre7`, `42.2.30.jre7`, and every higher stable default-line version through `42.7.15`
- `spring-core-5.3.17-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 104 queries for
  `org.springframework:spring-core`: `5.3.17` and every higher stable version in the default line through `7.1.1`
- `log4j-1.2.17-batch-osv.json`: `POST https://api.osv.dev/v1/querybatch` with 1 query for
  `log4j:log4j`: `1.2.17`
- `advisory-GHSA-jfh8-c2jp-5v3q.json`: `GET https://api.osv.dev/v1/vulns/GHSA-jfh8-c2jp-5v3q`
- `advisory-GHSA-226h-qrg4-8236.json`: `GET https://api.osv.dev/v1/vulns/GHSA-226h-qrg4-8236`
  (a Maven advisory with a last-affected range and no fixed version)
- `advisory-GHSA-22c5-cpvr-cfvq.json`: `GET https://api.osv.dev/v1/vulns/GHSA-22c5-cpvr-cfvq` (withdrawn)
- `advisory-CVE-2021-44228.json`: `GET https://api.osv.dev/v1/vulns/CVE-2021-44228`
  (a different 61 KB record with no Maven package)
