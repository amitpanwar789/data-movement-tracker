.PHONY: up demo test e2e browser failures monitoring load dlq replay-dlq logs down
PYTHON ?= python3
KAFKA = docker compose exec -T kafka /opt/kafka/bin

up:    ## build and start everything
	docker compose up -d --build --wait
demo:  ## run the main story against the running stack
	$(PYTHON) e2e/demo.py
test:  ## unit and component tests (needs Go, Java 21, Maven, Node 22 and Docker)
	cd s3-connector && go vet ./... && go test -race ./...
	cd ai-gateway && go vet ./... && go test -race ./...
	cd fake-ai && go vet ./... && go test -race ./...
	cd simulator && go vet ./... && go test -race ./...
	cd processor && mvn -B -q verify
	cd frontend && npm ci && npm run build && npm test
	docker run --rm --entrypoint promtool -v ./monitoring:/m:ro prom/prometheus:v3.17.0 test rules /m/alerts.test.yml
e2e: up  ## end-to-end tests against the running stack
	$(PYTHON) e2e/test_e2e.py
browser: up  ## the UI in a real browser against the running stack (needs Node 22)
	cd frontend && npm ci && npx playwright install chromium && npm run e2e
failures: up  ## kill and stop services mid-run, and check that nothing is lost
	$(PYTHON) e2e/test_failures.py
monitoring: up  ## cause real failures, and check that the right alerts fire (about 20 minutes)
	$(PYTHON) e2e/test_monitoring.py
load: up  ## one minute of load; watch http://localhost:3001
	docker compose exec -T simulator simulator load s3 -rate 200 -seconds 60
dlq:  ## list dead letters: where each came from and why, without its content
	$(KAFKA)/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic activity.v1.dlq --from-beginning --timeout-ms 8000 \
		--formatter-property print.headers=true --formatter-property print.value=false
replay-dlq:  ## after fixing the cause, process the dead letters that were not replayed before
	docker compose exec -T processor java -cp /app/processor.jar -Dloader.main=com.datamovement.processor.ReplayDeadLetters \
		org.springframework.boot.loader.launch.PropertiesLauncher
logs:
	docker compose logs -f processor ai-gateway s3-connector
down:  ## stop, and delete all stored data
	docker compose down -v
	find runtime -type f ! -name .gitkeep -delete
