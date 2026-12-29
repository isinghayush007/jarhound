# Samples

Six tiny Maven projects used as test data for the workspace server and the evaluation.

Some dependency versions here are deliberately old and vulnerable. They are on purpose.
Do not build, deploy or use these projects. They are not modules of the parent POM.

## Services

- `orders-service`: Log4j 2.14.1 (`log4j-core`) as a direct dependency. Affected by Log4Shell (CVE-2021-44228).
- `payments-service`: Commons Collections 3.2.1 as a direct dependency. Affected by CVE-2015-7501 (critical).
- `inventory-service`: Jackson Databind 2.9.10 as a direct dependency. Affected by many advisories, including CVE-2020-8840 (critical).
- `notifications-service`: `spring-boot-starter-log4j2` 2.5.7. Maven resolves seven packages; `log4j-core` 2.14.1 comes in
  transitively through `spring-boot-starter-log4j2`, so this service is also affected by Log4Shell.
- `storefront-service`: `spring-boot-starter-web` 2.5.7. Maven resolves 32 packages, including `log4j-api` 2.14.1 and
  `log4j-to-slf4j` 2.14.1 through `spring-boot-starter-logging`, but **no `log4j-core`**. It is a decoy for the Log4Shell question.
- `reports-service`: `commons-lang3` 3.22.0 and `guava` 33.8.0-jre. Maven resolves seven packages in total (including
  `failureaccess` 1.0.3, `listenablefuture` 9999.0-empty-to-avoid-conflict-with-guava, `jspecify` 1.0.1,
  `error_prone_annotations` 2.52.0 and `j2objc-annotations` 3.1). None has a known vulnerability on OSV.dev.

## How these facts were checked

On 2026-12-29, with Maven 3.9.9 (`mvn dependency:tree`, against Maven Central) and the OSV.dev query API:

- `orders-service`: `log4j-core` 2.14.1 has eight OSV advisories, including CVE-2021-44228 (critical, Log4Shell).
  The closest newer version with no known advisory is 2.25.4: 2.15.0 fixes Log4Shell but still has CVE-2021-45046, and
  the 2026 advisories (such as CVE-2026-34480) are fixed only in 2.25.4.
- `notifications-service`: `log4j-core` 2.14.1 is a transitive dependency of `spring-boot-starter-log4j2` 2.5.7.
- `storefront-service`: `log4j-api` 2.14.1 and `log4j-to-slf4j` 2.14.1 are present; `log4j-core` is not.
- `payments-service`: `commons-collections` 3.2.1 has two OSV advisories (CVE-2015-6420 high, CVE-2015-7501 critical).
- `inventory-service`: `jackson-databind` 2.9.10 has many OSV advisories, including critical ones.
- `reports-service`: `commons-lang3` 3.22.0, `guava` 33.8.0-jre and every transitive package they bring have no OSV advisory.
