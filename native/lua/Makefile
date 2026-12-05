include source.mk

BUILD := ../../target/lua-probe
SOURCE := $(BUILD)/lua-$(LUA_VERSION)
ARCHIVE := $(BUILD)/$(LUA_ARCHIVE)
CC ?= cc
CFLAGS ?= -O2 -Wall -Wextra

.PHONY: test shim
test: $(BUILD)/probe $(BUILD)/shim-test
	timeout 20s $(BUILD)/probe
	timeout 20s $(BUILD)/shim-test

shim: $(BUILD)/libtinymire-lua.so $(BUILD)/LUA-LICENSE

$(ARCHIVE):
	mkdir -p $(BUILD)
	curl --fail --location --silent --show-error $(LUA_URL) -o $@.tmp
	echo "$(LUA_SHA256)  $@.tmp" | sha256sum --check
	mv $@.tmp $@

$(SOURCE)/.patched: $(ARCHIVE) pattern-budget.patch
	mkdir -p $(BUILD)
	tar -xzf $(ARCHIVE) -C $(BUILD)
	cd $(SOURCE) && patch -p1 < $(abspath pattern-budget.patch)
	touch $@

$(BUILD)/probe: probe.c Makefile $(SOURCE)/.patched
	$(CC) $(CFLAGS) -std=c11 -pthread -I$(SOURCE)/src -o $@ probe.c \
		$(filter-out $(SOURCE)/src/lua.c $(SOURCE)/src/luac.c $(SOURCE)/src/onelua.c,$(wildcard $(SOURCE)/src/*.c)) -lm

$(BUILD)/libtinymire-lua.so: shim.c shim.h property-codec.c property-codec.h Makefile $(SOURCE)/.patched
	$(CC) $(CFLAGS) -std=c11 -fPIC -fvisibility=hidden -shared -I$(SOURCE)/src -o $@ shim.c property-codec.c \
		$(filter-out $(addprefix $(SOURCE)/src/,lua.c luac.c onelua.c linit.c ldblib.c liolib.c loslib.c loadlib.c),$(wildcard $(SOURCE)/src/*.c)) -lm

$(BUILD)/LUA-LICENSE: LUA-LICENSE
	cp $< $@

$(BUILD)/shim-test: shim-test.c shim.h Makefile $(BUILD)/libtinymire-lua.so $(BUILD)/LUA-LICENSE
	$(CC) $(CFLAGS) -std=c11 -pthread -I. -o $@ shim-test.c -L$(BUILD) \
		-Wl,-rpath,'$$ORIGIN' -ltinymire-lua
