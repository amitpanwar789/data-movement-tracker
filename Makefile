.PHONY: up demo test e2e logs down
PYTHON ?= python3

up:    ## build and start everything
	docker compose up -d --build --wait
demo:  ## run the main story against the running stack
	$(PYTHON) e2e/demo.py
test:  ## unit and component tests (needs Go, Java 21, Maven and Docker)
	cd s3-connector && go vet ./... && go test -race ./...
	cd ai-gateway && go vet ./... && go test -race ./...
	cd fake-ai && go vet ./... && go test -race ./...
	cd processor && mvn -B -q verify
e2e: up  ## end-to-end tests against the running stack
	$(PYTHON) e2e/test_e2e.py
logs:
	docker compose logs -f processor ai-gateway s3-connector
down:  ## stop, and delete all stored data
	docker compose down -v
	find runtime -type f ! -name .gitkeep -delete
