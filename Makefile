.PHONY: demo up infra reset run send verify test down

# Some Docker installs ship the 'docker compose' plugin, others only have the
# standalone 'docker-compose' binary (or neither, side by side, like this box).
# Prefer whichever is actually on PATH instead of hardcoding one.
DOCKER_COMPOSE := $(shell command -v docker-compose >/dev/null 2>&1 && echo docker-compose || echo "docker compose")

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
	# Polls DynamoDB directly rather than grepping app.log for debit lines:
	# Logback's file appender has been observed to silently stop writing
	# mid-run in this environment (JVM keeps working correctly, the file
	# just stops getting new bytes) — DynamoDB is the authoritative state
	# this whole pattern is built around, so it's what the wait condition
	# should actually trust.
	@export AWS_ACCESS_KEY_ID=test AWS_SECRET_ACCESS_KEY=test AWS_DEFAULT_REGION=us-east-1; \
	for i in $$(seq 1 120); do \
		n=$$(aws --endpoint-url=http://localhost:4566 dynamodb scan --table-name idempotency --select COUNT \
			--filter-expression '#s = :d' --expression-attribute-names '{"#s":"state"}' \
			--expression-attribute-values '{":d":{"S":"DONE"}}' --output json 2>/dev/null | jq -r '.Count // 0' 2>/dev/null); \
		[ "$${n:-0}" -ge 20 ] 2>/dev/null && exit 0; \
		kill -0 "$$(cat app.pid)" 2>/dev/null || { echo "app process died — last 40 lines of app.log:" >&2; tail -40 app.log >&2; exit 1; }; \
		sleep 0.5; \
	done; \
	echo "charges didn't finish processing within 60s — last 40 lines of app.log:" >&2; tail -40 app.log >&2; exit 1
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
	@echo "compiling"
	# Compiling explicitly, in the foreground, means a compile error shows up
	# right here and now, in normal Maven output — not buried inside the
	# backgrounded 'spring-boot:run' process below, where 'demo's wait loop
	# would only notice it indirectly after a 30s timeout.
	mvn -q compile
	@echo "starting the app in the background via 'mvn spring-boot:run', logging to app.log"
	# --logging.file.name tells Spring Boot's own Logback config to write
	# directly to app.log, bypassing Maven's console-output handling entirely.
	# That handling is what caused app.log to lag real state by minutes under
	# nohup (Maven buffers a forked child's piped-through stdout heavily with
	# no TTY on the other end) — writing the file straight from Logback avoids
	# that hop. Maven's own build/banner noise goes to mvn.log instead; nothing
	# depends on that one being real-time.
	#
	# Logback's file appender appends by default — unlike the shell '>' this
	# replaced, it won't truncate app.log on its own, so a stale run's content
	# (and a stale crash trace, confusingly) would otherwise leak into the next
	# one. Clear both logs explicitly before starting.
	@rm -f app.log mvn.log
	nohup mvn -q spring-boot:run -Dspring-boot.run.arguments="--logging.file.name=app.log" > mvn.log 2>&1 & echo $$! > app.pid
	@sleep 2
	@if ! pgrep -f "com.finedge.chargerecovery.ChargeRecoveryApplication" >/dev/null 2>&1; then \
		echo "note: no java process is running the app yet — it may still be starting, or it failed; check mvn.log and app.log"; \
	fi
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
