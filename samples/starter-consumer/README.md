# Sample: an application that uses the RateGuard starter

A separate Maven project with its own parent-less POM. It contains no RateGuard code.
What it adds to a plain Spring Boot application: the dependency in `pom.xml` and the
`rateguard` block in `application.yml`.

```powershell
# in the RateGuard repository: install the starter into your local Maven repository
mvn -pl rateguard-spring-boot-starter -am -DskipTests clean install

cd samples/starter-consumer
mvn package
java -jar target/orders-1.0.0.jar
```

The first 3 requests per minute to http://localhost:8080/api/orders answer 200, the
fourth 429. `/about` is not protected.

| Try | How |
| --- | --- |
| Off | `java -jar target/orders-1.0.0.jar --rateguard.enabled=false` |
| Overridden: one quota per `X-Tenant` header | `... --spring.profiles.active=per-tenant` |
| A stricter quota for `/api/orders/export`, more for premium keys | Settings in `PoliciesTest.SETTINGS`; [route policies](../../docs/STARTER.md#route-policies-and-client-groups) |
| One quota for several instances | `mvn -Predis package`, then `... --rateguard.backend=REDIS` with a Redis on localhost:6379 |
| Tests | `mvn test`, and with Docker `mvn -Predis test` |
| Another Spring Boot version | `mvn test "-Dspring-boot.version=4.2.1"` |

More: [docs/STARTER.md](../../docs/STARTER.md).
