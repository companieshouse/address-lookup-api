artifact_name       := address-lookup-api
api_module          := address-lookup-api
version             := "unversioned"

comma               := ,
space               := $(empty) $(empty)

# Released independently and invoked by terraform/groups/aurora before migrations.
db_bootstrap_lambda_module   := lambdas/db-bootstrap
db_bootstrap_lambda_artifact := address-lookup-db-bootstrap

# Released independently on the db-operation-lambda-X.Y.Z tag stream and invoked by the DB pipeline
# to apply a pinned Flyway snapshot. The module's artifactId follows the address-lookup-lambda-* naming.
db_operation_lambda_module   := lambdas/db-operation
db_operation_lambda_jar      := address-lookup-lambda-db-operation
db_operation_lambda_artifact := address-lookup-db-operation

# Acquisition Lambdas, each released independently on its own <name>-lambda-X.Y.Z tag stream
# (lambdas/<name>/version) and deployed by terraform/groups/acquisition. Upload gets its own
# stream when its code is ready.
download_lambda_module     := lambdas/download
download_lambda_jar        := address-lookup-lambda-download-latest
download_lambda_artifact   := address-lookup-download

extraction_lambda_module   := lambdas/extraction
extraction_lambda_jar      := address-lookup-lambda-extraction-latest
extraction_lambda_artifact := address-lookup-extraction

# The Upload Lambda applies COUs to the active tables (lambdas/upload/version).
upload_lambda_module   := lambdas/upload
upload_lambda_jar      := address-lookup-lambda-upload-latest
upload_lambda_artifact := address-lookup-upload

# Flyway migrations in database/migrations, released on the db-schema-X.Y.Z tag
# stream. Local repeatable seeds in database/local are never packaged.
db_schema_artifact  := address-lookup-db-schema
db_schema_root      := database
db_schema_contents  := migrations

LOCAL_API_PORT ?= 8080
LOCAL_API_TIMEOUT ?= 180
CONFIRM ?=
SQL ?=
FILE ?=
POSTCODE ?=
POSTCODES ?=
NODE ?=
NODES ?=
STATUS ?=
OUTPUT ?= human
MIN_COVERAGE ?= 0.80
PR ?=
PR_BRANCH ?=
PR_BASE ?=
ifeq ($(strip $(SONAR_HOST_URL)),)
SONAR_HOST_URL = https://sonarqube.companieshouse.gov.uk
endif
ifeq ($(strip $(SONAR_PROJECT_KEY)),)
SONAR_PROJECT_KEY = uk.gov.companieshouse:address-lookup-api
endif
export LOCAL_API_PORT LOCAL_API_TIMEOUT CONFIRM MIN_COVERAGE PR PR_BRANCH PR_BASE
export SONAR_HOST_URL SONAR_PROJECT_KEY
export SQL FILE POSTCODE POSTCODES
export NODE NODES STATUS OUTPUT
export MAKE_JACOCO_AUTO := true
MVN := bash scripts/maven.sh

.PHONY: all
all: build

.PHONY: clean
clean:
	$(MVN) clean
	rm -f $(artifact_name)-*.zip
	rm -f $(db_bootstrap_lambda_artifact)-*.zip
	rm -f $(db_operation_lambda_artifact)-*.zip
	rm -f $(download_lambda_artifact)-*.zip
	rm -f $(upload_lambda_artifact)-*.zip
	rm -f $(db_schema_artifact)-*.zip
	rm -f $(extraction_lambda_artifact)-*.zip
	rm -f $(artifact_name).jar
	rm -rf ./build-*
	rm -f ./build.log

.PHONY: build
build:
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(api_module) -am package -DskipTests=true
	cp ./$(api_module)/target/$(artifact_name)-$(version).jar ./$(artifact_name).jar

.PHONY: test
test: test-integration test-unit
	@# Help: Run all test-* targets (convenience method for developers)

.PHONY: test-unit
test-unit:
	@# Help: Run unit tests
	$(MVN) test -Dskip.integration.tests=true

.PHONY: lint-openapi
lint-openapi:
	npx --yes @redocly/cli@2.87.0 lint address-lookup-api/docs/openapi.yaml --config address-lookup-api/docs/redocly.yaml

.PHONY: tidy spotless-check
tidy:
	@bash scripts/spotless.sh tidy

spotless-check:
	@bash scripts/spotless.sh check

.PHONY: api-start api-stop api-restart db-start db-stop start stop db-reset
api-start api-stop api-restart db-start db-stop start stop db-reset:
	@bash scripts/local-services.sh $@

.PHONY: db
db:
	@docker compose -f compose.yaml exec postgres psql -X -U postgres -d address_lookup

.PHONY: db-exec
db-exec:
	@bash scripts/db-exec.sh

.PHONY: test-commands test-smoke coverage coverage-check sonar sonar-pr sonar-report
test-commands:
	bash scripts/tests/test_commands.sh
	bash scripts/tests/test_fetch_os_csv.sh
	bash scripts/tests/test_local_api_smoke.sh
	bash scripts/tests/test_postcodes.sh
	bash scripts/tests/test_add_postcode.sh
	bash scripts/tests/test_maven.sh
	bash scripts/tests/test_m2_check.sh
	bash scripts/tests/test_concourse.sh

.PHONY: install-fly concourse-status consource-status
install-fly:
	@bash scripts/install-fly.sh

concourse-status consource-status:
	@bash scripts/concourse-status.sh

test-smoke:
	bash scripts/local-api-smoke.sh

.PHONY: test-postcodes
test-postcodes:
	@$(MAKE) db-start
	@$(MAKE) api-restart
	@bash scripts/test-postcodes.sh

.PHONY: test-postcode
.PHONY: add-postcode
add-postcode:
	@bash scripts/add-postcode.sh

test-postcode:
	@bash scripts/test-postcodes.sh validate-single
	@$(MAKE) db-start
	@$(MAKE) api-restart
	@bash scripts/test-postcodes.sh single

coverage:
	$(MVN) clean verify -Pcoverage -Dskip.integration.tests=true

coverage-check:
	$(MVN) clean verify -Pcoverage -Dskip.integration.tests=true -Dcoverage.check.skip=false "-Dcoverage.minimum=$${MIN_COVERAGE}"

sonar sonar-pr sonar-report:
	@bash scripts/sonar.sh $@

.PHONY: test-integration
test-integration:
	@# Help: Run integration tests
	$(MVN) -pl $(api_module) -am integration-test verify -Dskip.unit.tests=true failsafe:verify


.PHONY: m2-check
m2-check:
	@# Help: Make sure ~/.m2/settings.xml is there and working with JFrog
	perl scripts/tests/m2-check.pl

.PHONY: test-flyway
test-flyway:
	@# Help: Test the Flyway database feed against fresh PostGIS
	bash scripts/tests/test_database_layout.sh
	$(MVN) -pl $(api_module) -am -Dit.test=DatabaseFeedIT -Dfailsafe.failIfNoSpecifiedTests=false -Dskip.unit.tests=true test-compile failsafe:integration-test failsafe:verify

.PHONY: test-db-bootstrap
test-db-bootstrap:
	@# Help: Run DB bootstrap unit tests (no Docker required)
	$(MVN) -pl $(db_bootstrap_lambda_module) -am test -Dskip.integration.tests=true

.PHONY: test-db-bootstrap-integration
test-db-bootstrap-integration:
	@# Help: Test bootstrap and first Flyway run as the non-master owner (requires Docker)
	$(MVN) -pl $(db_bootstrap_lambda_module) -am -Dit.test=DatabaseBootstrapIT -Dfailsafe.failIfNoSpecifiedTests=false verify

.PHONY: build-container
build-container: build
	docker build .

.PHONY: docker-image
docker-image: clean
	$(MVN) -pl $(api_module) -am package -Dskip.unit.tests=true -Dskip.integration.tests=true jib:dockerBuild

.PHONY: package
package:
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging version: $(version))
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(api_module) -am package -DskipTests=true
	$(eval tmpdir:=$(shell mktemp -d build-XXXXXXXXXX))
	cp ./$(api_module)/target/$(artifact_name)-$(version).jar $(tmpdir)/$(artifact_name).jar
	cd $(tmpdir); zip -r ../$(artifact_name)-$(version).zip *
	rm -rf $(tmpdir)

.PHONY: package-db-bootstrap-lambda
package-db-bootstrap-lambda:
	@# Help: Build the DB bootstrap Lambda release
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging DB bootstrap Lambda version: $(version))
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(db_bootstrap_lambda_module) -am package -DskipTests=true
	cp ./$(db_bootstrap_lambda_module)/target/$(db_bootstrap_lambda_artifact)-$(version)-lambda.jar ./$(db_bootstrap_lambda_artifact)-$(version).zip

.PHONY: package-db-operation-lambda
package-db-operation-lambda:
	@# Help: Build the DB operation Lambda release as $(db_operation_lambda_artifact)-<version>.zip
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging DB operation Lambda version: $(version))
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(db_operation_lambda_module) -am package -DskipTests=true
	cp ./$(db_operation_lambda_module)/target/$(db_operation_lambda_jar)-$(version)-lambda.jar ./$(db_operation_lambda_artifact)-$(version).zip

.PHONY: package-download-lambda
package-download-lambda:
	@# Help: Build the acquisition Download Lambda release as $(download_lambda_artifact)-<version>.zip
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging Download Lambda version: $(version))
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(download_lambda_module) -am package -Dskip.unit.tests=true -Dskip.integration.tests=true
	cp ./$(download_lambda_module)/target/$(download_lambda_jar).jar ./$(download_lambda_artifact)-$(version).zip

.PHONY: package-extraction-lambda
package-extraction-lambda:
	@# Help: Build the acquisition Extraction Lambda release as $(extraction_lambda_artifact)-<version>.zip
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging Extraction Lambda version: $(version))
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(extraction_lambda_module) -am package -Dskip.unit.tests=true -Dskip.integration.tests=true
	cp ./$(extraction_lambda_module)/target/$(extraction_lambda_jar).jar ./$(extraction_lambda_artifact)-$(version).zip

.PHONY: package-upload-lambda
package-upload-lambda:
	@# Help: Build the Upload Lambda release as $(upload_lambda_artifact)-<version>.zip
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging Upload Lambda version: $(version))
	$(MVN) versions:set -DnewVersion=$(version) -DgenerateBackupPoms=false
	$(MVN) -pl $(upload_lambda_module) -am package -Dskip.unit.tests=true -Dskip.integration.tests=true
	cp ./$(upload_lambda_module)/target/$(upload_lambda_jar).jar ./$(upload_lambda_artifact)-$(version).zip

.PHONY: test-upload-lambda
test-upload-lambda:
	@# Help: Run Upload Lambda unit tests (no Docker required)
	$(MVN) -pl $(upload_lambda_module) -am test -Dskip.integration.tests=true

.PHONY: test-upload-lambda-integration
test-upload-lambda-integration:
	@# Help: Run Upload Lambda integration tests against PostGIS (requires Docker)
	$(MVN) -pl $(upload_lambda_module) -am verify -Dskip.unit.tests=true

.PHONY: package-db-schema
package-db-schema:
	@# Help: Package production Flyway migrations as $(db_schema_artifact)-<version>.zip
ifndef version
	$(error No version given. Aborting)
endif
	$(info Packaging db-schema version: $(version))
	rm -f $(CURDIR)/$(db_schema_artifact)-$(version).zip
	cd $(db_schema_root) && zip -X -r $(CURDIR)/$(db_schema_artifact)-$(version).zip $(db_schema_contents)

.PHONY: deps
deps:
	@# Help: Install dependencies
	brew install kafka

.PHONY: dependency-check
dependency-check: lint-openapi build package
	$(MVN) install -DskipTests -Dskip.integration.tests=true
	dependency-check-runner --repo-name=address-lookup-api

.PHONY: lint
lint: lint/docker-compose
	@# Sonar analysis must be explicitly requested with make sonar or make sonar-pr.

.PHONY: lint/docker-compose
lint/docker-compose:
	@# Help: Lint docker file
	docker compose -f compose.yaml config --quiet
