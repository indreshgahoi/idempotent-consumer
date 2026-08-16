.PHONY: up infra run send verify test down

up:
	docker compose up -d
	@echo "waiting for LocalStack to become healthy..."
	@until docker inspect --format='{{.State.Health.Status}}' idempotent-consumer-localstack 2>/dev/null | grep -q healthy; do sleep 2; done
	@echo "LocalStack is up."

infra:
	./scripts/setup-infra.sh

run:
	@echo "starting the app in the background, logging to app.log"
	nohup mvn -q spring-boot:run > app.log 2>&1 & echo $$! > app.pid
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
	docker compose down -v
