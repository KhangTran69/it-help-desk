# IT Helpdesk & Asset Management System

An educational portfolio project: a containerized Spring Boot IT help desk and asset management application. It is a single deployable application, not a microservice system, using Java 21, Spring Boot 3.5, Thymeleaf, Spring Data JPA, MySQL, Flyway, Redis, Spring Security, and BCrypt. Project history lives in [CHANGELOG.md](CHANGELOG.md).

## Quick Start

1. Copy .env.example to .env.
2. Replace the database and JWT placeholder values with unique local secrets. Never commit .env.
3. Run:

   ~~~bash
   docker compose up --build
   ~~~

Open [http://localhost:8080](http://localhost:8080). Compose publishes the app on loopback by default; change `APP_PORT` to select another host port. To expose it through a network ingress, override the Compose port mapping deliberately. Health check: [http://localhost:8080/actuator/health](http://localhost:8080/actuator/health). MySQL data persists in a Docker volume; docker compose down -v deletes that volume.

Public employee self-registration is disabled by default in Compose. Set `HELPDESK_REGISTRATION_ENABLED=true` in `.env` only when the deployment intentionally accepts unverified employee sign-ups. This project does not currently provide a staff account-provisioning screen, so deployments that keep registration disabled need to provision accounts through a trusted administrative process.

For local development without Docker:

~~~bash
mkdir -p .demo-data
JWT_SECRET="local-demo-jwt-secret-with-at-least-32-bytes" mvn spring-boot:run -Dspring-boot.run.profiles=h2,demo -Dspring-boot.run.arguments="--server.address=127.0.0.1 --server.port=18080 --spring.datasource.url=jdbc:h2:file:./.demo-data/helpdesk;MODE=MySQL;DB_CLOSE_DELAY=-1"
~~~

The `h2,demo` profiles are for local demonstration only. These commands keep demo data in the ignored, per-worktree `.demo-data/` directory, listen on `127.0.0.1:18080`, and do not use the default `data/` directory. Never enable `demo` on a public deployment or in production Compose. The normal `docker compose up` path uses MySQL and does not seed demo data. Compose continues to publish on port 8080 by default; set `APP_PORT` to choose another host port.

Demo credentials (local only): `employee` / `employee123` and `technician` / `technician123`. The demo profile seeds one open, unassigned network ticket titled **Demo: Laptop cannot connect to Wi-Fi**. The ticket persists across restarts and can be changed during the walkthrough; the initializer reuses the sample ticket on later starts.

### Local demo walkthrough

1. Start the local-only H2 demo command above and open <http://localhost:18080/login>.
2. Sign in as `employee`, open **My Tickets**, and select **View progress** for the demo ticket.
3. Sign out, then sign in as `technician`. Open the ticket queue, select the demo ticket, and change its status to **IN_PROGRESS**.
4. Change the status to **RESOLVED** and enter a resolution note. Resolution requires a note.
5. Sign out and sign in again as `employee`. Open **My Tickets** to confirm the ticket progress shows the resolved status and note.
6. The interactive demo seeds only `employee` and `technician`, so it has no second employee account for an ownership check. To verify that boundary, run `mvn --batch-mode --no-transfer-progress -Dtest=TicketWebSecurityIntegrationTest test`; its API integration test confirms an employee receives 404 when requesting another employee's ticket.

To restore the original open demo ticket, stop this local demo application and remove only its scratch H2 files, then run the same `h2,demo` command again. This does not remove or reset `data/helpdesk.mv.db`, `data/helpdesk.trace.db`, or any Compose data:

~~~bash
rm -f .demo-data/helpdesk.mv.db .demo-data/helpdesk.trace.db
JWT_SECRET="local-demo-jwt-secret-with-at-least-32-bytes" mvn spring-boot:run -Dspring-boot.run.profiles=h2,demo -Dspring-boot.run.arguments="--server.address=127.0.0.1 --server.port=18080 --spring.datasource.url=jdbc:h2:file:./.demo-data/helpdesk;MODE=MySQL;DB_CLOSE_DELAY=-1"
~~~

This removes only the scratch H2 demo database for this worktree. Do not use `docker compose down -v` as a demo reset; that removes the Compose MySQL and Redis volumes. Lifecycle changes to the seeded ticket persist until the scratch H2 files are reset as described above.

## Features

- Role-based employee and technician experiences, enforced by Spring Security and service-level ownership checks.
- Employees submit tickets, track only their own requests, follow an Open → In Progress → Resolved → Closed timeline, and add public comments.
- Technicians search, filter, paginate, sort, assign, edit, and update tickets; internal notes remain private to technicians.
- Resolution and closure require notes. Ticket edits use optimistic locking to reject stale updates rather than silently overwrite newer changes.
- Asset edits, assignment, unassignment, and deletion carry a version and reject stale submissions with HTTP 409.
- Ticket activity history, asset inventory management, duplicate asset-tag validation, and paginated asset search.
- Elapsed-time SLA targets are configurable by priority. The clock starts when submitted, pauses in Resolved/Closed, resumes with the remaining allowance when reopened, and recalculates the remaining allowance when priority changes.
- The technician dashboard links to an overdue-ticket view, with overdue filters retained while paging results.
- Technicians can enable or disable accounts. Disabled accounts cannot sign in, existing browser sessions are ended on the next request, and issued JWTs stop authenticating immediately.
- Browser and API login attempts are throttled after five failures per username and client address.
- REST clients receive a refresh token at login; `POST /api/auth/refresh` exchanges it (and rotates it) for a fresh access-token pair. Refresh tokens cannot call API endpoints directly, and disabled accounts cannot mint new tokens.
- In-app notifications can also go out by email when SMTP is configured (`MAIL_ENABLED=true` plus a `MAIL_HOST`); Mailpit provides a local inbox via `docker compose --profile mail up`.
- An SLA escalation sweep runs periodically: tickets past their due time get one notification to the reporter and technician, a `helpdesk.sla.breached` metric increment, and a persisted notified-at timestamp so the sweep never repeats itself.
- Timestamps are stored in UTC and shown in Philippine Time (PHT).
- Requests receive a validated or generated `X-Request-ID`, included in responses and logs.
- Dashboard metrics are cached with Redis; cache failures fall back gracefully.
- All inline JavaScript lives in external files; the Content-Security-Policy serves `script-src 'self'` with no inline-script allowances.
- Browser pages use session authentication with CSRF protection. REST endpoints run in a separate stateless security chain and accept JWT bearer tokens only; a browser session cookie cannot authenticate API requests.
- REST ticket comments honor ownership and technician visibility. Ticket update, assignment, and status requests require the current version and reject stale edits with HTTP 409. REST timestamps use explicit UTC offsets; browser dates are labeled PHT.
- OpenAPI documentation and Spring Boot Actuator health and metrics endpoints.
- Optional Prometheus and Grafana monitoring with request/error charts and alert rules.

## Architecture

This project is a layered Spring Boot monolith: Thymeleaf and REST controllers call transactional services, which use Spring Data JPA repositories. Flyway manages the relational schema. Redis is an optional cache service in Compose; it does not make the app a separately deployed microservice.

~~~mermaid
flowchart LR
  Browser[Thymeleaf browser UI] --> App[Spring Boot application]
  Client[REST client with JWT] --> App
  App --> MySQL[(MySQL + Flyway)]
  App --> Redis[(Redis cache)]
~~~

Key packages: web for browser routes, api for JSON endpoints, service for business rules, repo for persistence, security for JWT support, and events for ticket audit events.

### Review map: account access

| Change area | Read first | Focused tests |
|---|---|---|
| Public registration gate and enabled sign-up flow | [`RegistrationController.java`](src/main/java/com/example/helpdesk/web/RegistrationController.java), [`application.yml`](src/main/resources/application.yml), and [`docker-compose.yml`](docker-compose.yml) | [`RegistrationControllerTest`](src/test/java/com/example/helpdesk/web/RegistrationControllerTest.java) covers the default-disabled GET and POST; [`RegistrationControllerEnabledTest`](src/test/java/com/example/helpdesk/web/RegistrationControllerEnabledTest.java) covers the enabled flow. |
| Disable or re-enable an account, including existing sessions and JWTs | [`AccountAdminController.java`](src/main/java/com/example/helpdesk/web/AccountAdminController.java), [`EnabledAccountFilter.java`](src/main/java/com/example/helpdesk/security/EnabledAccountFilter.java), and [`SecurityConfig.java`](src/main/java/com/example/helpdesk/config/SecurityConfig.java) | [`AccountAdminControllerSecurityTest`](src/test/java/com/example/helpdesk/web/AccountAdminControllerSecurityTest.java) covers authorization and CSRF; [`TicketWebSecurityIntegrationTest`](src/test/java/com/example/helpdesk/web/TicketWebSecurityIntegrationTest.java) covers existing-session and JWT rejection. |

Registration behavior crosses controller code and the Compose-provided default, so verify both configuration paths when changing its gate. These focused tests do not cover every account or login behavior in the repository.

## Roles and Ticket Safety

Employees can create tickets and access their own /my-tickets progress pages. Technician-only dashboard, queue, ticket-management, and asset routes are protected server-side. Employee ticket details and comments are scoped to the authenticated owner; internal technician notes are not shown to employees.

CSRF remains enabled for browser forms. The API accepts bearer tokens from POST /api/auth/login; configure a unique JWT_SECRET via the environment. BCrypt is used for account passwords. Demo accounts are seeded only with the explicit demo profile.

## REST API and Monitoring

- OpenAPI JSON: [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs). The bundled Swagger UI is omitted because the published bundle includes a vulnerable dependency.
- Login: POST /api/auth/login with a username and password JSON body; the response includes a short-lived access token and a 7-day refresh token
- Refresh: POST /api/auth/refresh with `{"refreshToken": "..."}` returns a fresh token pair (rotated)
- Ticket endpoints: /api/tickets
- Asset endpoints: /api/assets
- Health: /actuator/health
- Metrics: /actuator/metrics (available metrics depend on the active environment)

Send the returned token as Authorization: Bearer <token>. Technician API actions require a technician role; /api/tickets/my returns tickets scoped to the signed-in user.

Ticket update requests must include the version returned in the ticket JSON. Status and assignment requests pass the same value as a `version` query parameter. Reload a ticket after HTTP 409 before retrying. Employees can use `/api/tickets/my/{id}` and the ticket comment endpoints only for their own requests; internal notes are visible to technicians only.

## Database Migrations

- V1__init.sql: users, tickets, assets, ticket history, and base indexes.
- V2__audit_fields.sql: audit field-diff columns.
- V3__add_indexes.sql: indexes for common ticket, asset, user, and history queries.
- V4__ticket_comments_and_optimistic_lock.sql: public/internal comments and ticket versioning.
- V5__asset_version_and_ticket_sla.sql: asset optimistic locking and SLA clock fields.
- V6__add_account_enabled_flag.sql: account access state.
- V8__ticket_status_check.sql: `tickets.status` must be `OPEN`, `IN_PROGRESS`, `RESOLVED`, or `CLOSED`.

SLA defaults are 24 hours for High, 3 days for Medium, and 14 days for Low. They are elapsed-time targets, not business-hours targets. Override them with `SLA_HIGH_SECONDS`, `SLA_MEDIUM_SECONDS`, and `SLA_LOW_SECONDS`. Existing open tickets begin tracking after migration; existing resolved/closed tickets start paused.

## Tests

Run the Maven suite:

~~~bash
mvn verify
~~~

Requires JDK 21 (the build targets Java 21).

Run the Selenium browser workflow locally (requires Chrome/Chromium):

~~~bash
mvn verify -Dbrowser.tests=true
~~~

Testcontainers exercises MySQL migrations and Redis cache invalidation when Docker is available. CI runs Maven verification, the browser flow, and a container image build.

## Monitoring and Database Recovery

The optional monitoring stack is available with `docker compose --profile observability up --build`. Grafana is bound to `127.0.0.1:3000`; set a unique `GRAFANA_ADMIN_PASSWORD` in `.env`. Prometheus scrapes the application only over the private Compose network. Alert rules cover application availability and elevated server errors.

Create a SQL backup with `scripts/backup-mysql.sh [output.sql]`. Restore only into a confirmed target database with `scripts/restore-mysql.sh backup.sql`; the script asks for the word `RESTORE`. Practice against a disposable Compose project and isolated volume before relying on this procedure. Backups contain sensitive ticket and account data and must be stored encrypted with restricted access. A disposable drill verified this procedure end to end on 2026-10-29; see `docs/operations.md` for the record.

## Staging Preparation

Manual workflows are provided for tagged GHCR publishing and EC2 staging deployment through AWS Systems Manager. The deploy workflow remains skipped until its staging variables are configured. It expects EC2, ECR, SSM Parameter Store, an external MySQL/Redis endpoint, and a host HTTPS reverse proxy. Follow [the operations guide](docs/operations.md) before enabling it. No cloud deployment or public image has been performed by this repository change.

Local and demo profiles use an in-memory login throttle that resets on restart. The production profile defaults to a Redis-backed shared store through `LOGIN_THROTTLE_SHARED_STORE=true`; setting it to `false` switches to process-local throttling and does not coordinate attempts across replicas. Password reset email is not implemented because no mail provider is configured.

## Current Screenshots

![Employee ticket progress](docs/screenshots/employee-ticket-progress.png)

![Technician ticket detail](docs/screenshots/technician-ticket-detail.png)

## Known Limitations

- No AWS or other hosted deployment is configured; CI builds the image but does not publish or deploy it.
- Browser sessions are in-JVM; scaling to multiple instances requires session externalization or sticky sessions (the SLA sweep is already ShedLock-guarded).
- JWT revocation lists are not implemented; access tokens expire quickly by default, refresh tokens rotate on use, and disabling an account immediately rejects both token types.
- Local login throttling is in-memory and does not coordinate across replicas; the production profile defaults to the Redis-backed shared store.
- Password recovery is not implemented (accounts have an optional email address, but no reset flow yet).
- Email delivery is plain-text, best-effort, and silent when SMTP is not configured; there are no digest or rich-template emails.
- The SLA escalation sweep is process-local; multi-instance deployments need ShedLock or an equivalent distributed lock.
- The Prometheus alert receiver sends to Mailpit locally; point Alertmanager at a real provider before relying on it.
- This is a portfolio/demo application, not a production deployment.
