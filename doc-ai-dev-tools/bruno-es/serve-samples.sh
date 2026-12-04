#!/bin/sh
# Serves samples/ on localhost for the "By reference" step.
exec python3 -m http.server 9995 --bind 127.0.0.1 --directory "$(dirname "$0")/samples"
