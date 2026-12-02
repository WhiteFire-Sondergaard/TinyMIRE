include source.mk

BUILD := ../../target/lua-probe
SOURCE := $(BUILD)/lua-$(LUA_VERSION)
ARCHIVE := $(BUILD)/$(LUA_ARCHIVE)
CC ?= cc
CFLAGS ?= -O2 -Wall -Wextra

.PHONY: test
test: $(BUILD)/probe
	timeout 20s $(BUILD)/probe

$(ARCHIVE):
	mkdir -p $(BUILD)
	curl --fail --location --silent --show-error $(LUA_URL) -o $@.tmp
	echo "$(LUA_SHA256)  $@.tmp" | sha256sum --check
	mv $@.tmp $@

$(SOURCE)/.patched: $(ARCHIVE) pattern-budget.patch
	mkdir -p $(BUILD)
	tar -xzf $(ARCHIVE) -C $(BUILD)
	cd $(SOURCE) && patch -p1 < ../../../native/lua/pattern-budget.patch
	touch $@

$(BUILD)/probe: probe.c $(SOURCE)/.patched
	$(CC) $(CFLAGS) -std=c11 -pthread -I$(SOURCE)/src -o $@ probe.c \
		$(filter-out $(SOURCE)/src/lua.c $(SOURCE)/src/luac.c $(SOURCE)/src/onelua.c,$(wildcard $(SOURCE)/src/*.c)) -lm
