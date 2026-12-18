JOSM_JAR ?= /usr/share/josm-bin/lib/josm-bin.jar
JTS_JAR ?= $(HOME)/.local/share/JOSM/plugins/jts.jar
ORT_JAR ?= build/dependencies/onnxruntime-1.32.0.jar
SOURCES := $(shell find src/main/java -name '*.java')
TEST_SOURCES := $(shell find src/test/java -name '*.java' 2>/dev/null)
TRANSLATIONS := src/main/i18n/ko.tsv
TRANSLATION_COMPILER := tools/CompileTranslations.java
PLUGIN := build/buildingdetector.jar
LICENSE_FILES := LICENSE THIRD_PARTY_NOTICES.md licenses/onnxruntime-LICENSE.txt

.PHONY: all check

all: $(PLUGIN)

$(PLUGIN): $(SOURCES) $(TRANSLATIONS) $(TRANSLATION_COMPILER) manifest.mf Makefile $(JOSM_JAR) $(JTS_JAR) $(ORT_JAR) $(LICENSE_FILES)
	rm -rf build/classes/ai/onnxruntime
	mkdir -p build/classes
	javac --release 17 -encoding UTF-8 -cp "$(JOSM_JAR):$(JTS_JAR):$(ORT_JAR)" -d build/classes $(SOURCES)
	java $(TRANSLATION_COMPILER) $(TRANSLATIONS) build/classes/data
	cd build/classes && jar xf "$(abspath $(ORT_JAR))" ai/onnxruntime ThirdPartyNotices.txt
	jar --create --file "$@" --manifest manifest.mf -C build/classes . $(LICENSE_FILES)

check: $(PLUGIN)
	mkdir -p build/test-classes
	javac --release 17 -encoding UTF-8 -cp "$(JOSM_JAR):$(JTS_JAR):$(PLUGIN)" -d build/test-classes $(TEST_SOURCES)
	java -Djava.awt.headless=true -cp "$(JOSM_JAR):$(JTS_JAR):$(PLUGIN):build/test-classes" org.openstreetmap.josm.plugins.buildingdetector.BuildingDetectorTest $(ARGS)
