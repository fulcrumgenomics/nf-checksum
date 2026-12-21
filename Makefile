.PHONY: all
all: assemble

.PHONY: assemble
assemble:
	./gradlew assemble

.PHONY: test
test:
	./gradlew test --warning-mode all

.PHONY: e2e
e2e:
	NF_CHECKSUM_E2E=1 bash scripts/e2e.sh

.PHONY: clean
clean:
	rm -rf .nextflow*
	rm -rf work
	rm -rf build
	./gradlew clean

.PHONY: install
install:
	./gradlew install

.PHONY: release
release:
	./gradlew releasePlugin
