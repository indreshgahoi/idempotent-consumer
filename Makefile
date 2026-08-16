.PHONY: demo up infra reset run send verify test down

# Some Docker installs ship the 'docker compose' plugin, others only have the
# standalone 'docker-compose' binary (or neither, side by side, like this box).
# Prefer whichever is actually on PATH instead of hardcoding one.
DOCKER_COMPOSE := $(shell command -v docker-compose >/dev/null 2>&1 && echo docker-compose || echo "docker compose")

# Whatever JDK 'mvn' actually resolves to (via JAVA_HOME, toolchains, etc.) is
# what compiled the jar. If 'run' below just called bare 'java', it would
# resolve through PATH instead — which, on a box with several JDKs installed,
# can silently be a *different* JDK than JAVA_HOME points Maven at. The app
# then fails to start with UnsupportedClassVersionError, but since that
# happens in the backgrounded process, nothing surfaces it — 'demo' just
# hangs forever waiting for a "Started" line that will never come. Deriving
# JAVA_BIN from Maven's own reported runtime guarantees build and run always
# agree, regardless of what the invoking shell's PATH happens to be.
JAVA_BIN := $(shell mvn -v 2>/dev/null | awk -F'runtime: ' '/Java version/{print $$2 "/bin/java"; exit}')
ifeq ($(JAVA_BIN),)
JAVA_BIN := java
endif

# Hermetic end-to-end proof: stop any previous app run, bring up LocalStack,
# reset the table/queues to a clean slate, build+run the app, send 20 charges
# with ~30% resent as duplicates, and verify every one was debited exactly
# once. Safe to run back-to-back — 'reset' is what makes that true.
demo:
	@if [ -f app.pid ] && kill -0 "$$(cat app.pid)" 2>/dev/null; then \
		echo "stopping previous app run (pid $$(cat app.pid))..."; \
		kill "$$(cat app.pid)" 2>/dev/null || true; \
		for i in $$(seq 1 20); do kill -0 "$$(cat app.pid)" 2>/dev/null || break; sleep 0.5; done; \
	fi
	@rm -f app.pid
	$(MAKE) up
	$(MAKE) reset
	$(MAKE) run
	@echo "waiting for the app to finish starting..."
	@for i in $$(seq 1 60); do \
		grep -qE "Started ChargeRecoveryApplication" app.log 2>/dev/null && exit 0; \
		kill -0 "$$(cat app.pid)" 2>/dev/null || { echo "app process died on startup — last 40 lines of app.log:" >&2; tail -40 app.log >&2; exit 1; }; \
		sleep 0.5; \
	done; \
	echo "app didn't start within 30s — last 40 lines of app.log:" >&2; tail -40 app.log >&2; exit 1
	./scripts/send-messages.sh --count 20 --duplicate-rate 0.3
	@echo "waiting for all 20 charges to be processed..."
	@until [ "$$(grep -c 'CORE-BANKING DEBIT' app.log 2>/dev/null || echo 0)" -ge 20 ]; do sleep 0.5; done
	@sleep 3
	$(MAKE) verify
	@echo "=== demo passed: every chargeId debited exactly once ==="

up:
	$(DOCKER_COMPOSE) up -d
	@echo "waiting for LocalStack to become healthy..."
	@until docker inspect --format='{{.State.Health.Status}}' idempotent-consumer-localstack 2>/dev/null | grep -q healthy; do sleep 2; done
	@echo "LocalStack is up."

infra:
	./scripts/setup-infra.sh

reset:
	./scripts/setup-infra.sh --reset

run:
	@echo "building the jar"
	mvn -q package -DskipTests
	@echo "starting the app in the background, logging to app.log"
	# Runs the built jar directly rather than 'mvn spring-boot:run': the latter
	# forks a child JVM and pipes its output back through Maven's own process
	# handling, which buffers heavily when there's no TTY on the other end (as
	# under nohup here) — log lines can lag the real state by minutes, which
	# breaks 'make verify's log cross-check. A plain java process's stdout
	# doesn't have that extra hop.
	nohup $(JAVA_BIN) -jar target/*.jar > app.log 2>&1 & echo $$! > app.pid
	@sleep 2
	@echo "pid $$(cat app.pid) — tail -f app.log to watch it, 'make down' to stop it"

send:
	./scripts/send-messages.sh $(ARGS)

verify:
	APP_LOG=app.log ./scripts/verify.sh

test:
	mvn test

down:
	@if [ -f app.pid ]; then kill $$(cat app.pid) 2>/dev/null || true; rm -f app.pid; fi
	$(DOCKER_COMPOSE) down -v
