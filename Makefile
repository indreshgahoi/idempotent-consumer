.PHONY: up infra run send verify test down

# Some Docker installs ship the 'docker compose' plugin, others only have the
# standalone 'docker-compose' binary (or neither, side by side, like this box).
# Prefer whichever is actually on PATH instead of hardcoding one.
DOCKER_COMPOSE := $(shell command -v docker-compose >/dev/null 2>&1 && echo docker-compose || echo "docker compose")

up:
	$(DOCKER_COMPOSE) up -d
	@echo "waiting for LocalStack to become healthy..."
	@until docker inspect --format='{{.State.Health.Status}}' idempotent-consumer-localstack 2>/dev/null | grep -q healthy; do sleep 2; done
	@echo "LocalStack is up."

infra:
	./scripts/setup-infra.sh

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
	nohup java -jar target/*.jar > app.log 2>&1 & echo $$! > app.pid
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
