#!/usr/bin/env bash
# Starts the Notion Agent.
# Usage: ./start.sh [--https] [--local] [--rebuild]
#   --https    serve https://localhost:8443 with a self-signed certificate (needed for Slack sign-in)
#   --local    use a local model (llama.cpp / Ollama, see application-local.properties) instead of Groq
#   --rebuild  force a fresh build
set -euo pipefail
cd "$(dirname "$0")"   # .env and data/ are read from the project folder

# Java 21+
if ! command -v java >/dev/null 2>&1; then
  echo "Java is not installed. Install JDK 21 or newer." >&2; exit 1
fi
JAVA_MAJOR=$(java -version 2>&1 | awk -F'"' '/version/ {split($2, v, "."); print v[1]}')
if [ "${JAVA_MAJOR:-0}" -lt 21 ]; then
  echo "Java $JAVA_MAJOR found; Java 21 or newer is required." >&2; exit 1
fi

# .env with a real Groq key
if [ ! -f .env ]; then
  cp .env.example .env
  echo "Created .env from .env.example. Put your Groq key in it (https://console.groq.com/keys), then run ./start.sh again." >&2
  exit 1
fi
HTTPS=false; REBUILD=false; LOCAL=false
for arg in "$@"; do
  case "$arg" in
    --https) HTTPS=true ;;
    --local) LOCAL=true ;;
    --rebuild) REBUILD=true ;;
    *) echo "Unknown option: $arg (use --https, --local, --rebuild)" >&2; exit 1 ;;
  esac
done

if [ "$LOCAL" = true ]; then
  # The local model server must be up (default: llama-server on port 8081).
  LLM_URL=$(grep -E '^LOCAL_LLM_URL=' .env 2>/dev/null | tail -1 | cut -d= -f2- | tr -d '"'"'"' ' || true)
  LLM_URL=${LOCAL_LLM_URL:-${LLM_URL:-http://localhost:8081/v1}}
  if ! curl -sf -m 3 "$LLM_URL/models" >/dev/null; then
    echo "No model server at $LLM_URL. Start one first, e.g.:" >&2
    echo "  llama-server -hf Qwen/Qwen3-4B-GGUF:Q4_K_M --jinja -c 16384 -ngl 99 --port 8081" >&2
    exit 1
  fi
  echo "Using the local model at $LLM_URL"
else
  GROQ_KEY=$(grep -E '^GROQ_API_KEY=' .env | tail -1 | cut -d= -f2- | tr -d '"'"'"' ')
  if [ -z "$GROQ_KEY" ] || [ "$GROQ_KEY" = "gsk_your_groq_key" ]; then
    echo "Set GROQ_API_KEY in .env first (https://console.groq.com/keys)." >&2; exit 1
  fi
fi


# Build when the jar is missing, outdated, or --rebuild is passed
JAR=target/notion-agent-0.1.0.jar
if [ "$REBUILD" = true ] || [ ! -f "$JAR" ] || [ -n "$(find src pom.xml -newer "$JAR" -print -quit)" ]; then
  echo "Building..."
  ./mvnw -q -DskipTests package
fi

if [ "$HTTPS" = true ]; then
  # Self-signed certificate for localhost; browsers warn once, accept it to continue.
  if [ ! -f data/localhost.p12 ]; then
    mkdir -p data
    keytool -genkeypair -alias localhost -keyalg RSA -keysize 2048 -validity 825 \
      -dname "CN=localhost" -ext "SAN=dns:localhost,ip:127.0.0.1" \
      -keystore data/localhost.p12 -storetype PKCS12 \
      -storepass "${LOCAL_TLS_PASSWORD:-notion-agent-local}" >/dev/null 2>&1
    chmod 600 data/localhost.p12
    echo "Created a self-signed certificate in data/localhost.p12"
  fi
  echo "Starting Notion Agent on https://localhost:8443  (Ctrl+C to stop)"
  PROFILES=https; [ "$LOCAL" = true ] && PROFILES=https,local
  exec java -jar "$JAR" --spring.profiles.active=$PROFILES
fi

PORT=$(grep -E '^server.port=' src/main/resources/application.properties | cut -d= -f2)
echo "Starting Notion Agent on http://localhost:${PORT:-8080}  (Ctrl+C to stop)"
if [ "$LOCAL" = true ]; then exec java -jar "$JAR" --spring.profiles.active=local; fi
exec java -jar "$JAR"
