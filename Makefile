.PHONY: run ingest repl test test-js lint uberjar deploy check-config clean

# Targets that talk to Pi-hole or the Deco load .env (gitignored) first.
LOAD_ENV := set -a; [ -f .env ] && . ./.env; set +a;
JAR := target/whiterose.jar

run:            ## Web UI + scheduled ingest on http://127.0.0.1:8053
	$(LOAD_ENV) clojure -M:native:run serve

ingest:         ## One ingest run (ARGS="--backfill-days 30")
	$(LOAD_ENV) clojure -M:native:run ingest $(ARGS)

check-config:   ## Validate the environment
	$(LOAD_ENV) clojure -M:native:run check-config

repl:           ## nREPL with dev + test paths (port in .nrepl-port)
	$(LOAD_ENV) clojure -M:native:dev -m nrepl.cmdline

test:           ## All tests (offline: no Pi-hole or Deco needed)
	clojure -M:native:test

test-js:        ## The page's pure JavaScript (Node's built-in runner, no dependencies)
	node --test test/js/

lint:
	clojure -M:lint

uberjar:        ## target/whiterose.jar, runnable with `java -jar` on the Pi
	clojure -T:build uber

# Copy the jar and deploy/ to the Pi and run the installer there:
#   make deploy PI=pi@raspberrypi.local
deploy: uberjar
	@test -n "$(PI)" || { echo "Usage: make deploy PI=user@host"; exit 1; }
	ssh $(PI) 'mkdir -p /tmp/whiterose-install'
	scp $(JAR) deploy/install.sh deploy/whiterose.service deploy/whiterose.env.example deploy/device-names.example.txt $(PI):/tmp/whiterose-install/
	ssh -t $(PI) 'cd /tmp/whiterose-install && sudo sh install.sh whiterose.jar'

clean:
	rm -rf target .cpcache
