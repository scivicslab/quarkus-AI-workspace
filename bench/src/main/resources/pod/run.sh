#!/bin/bash
# Runs one task with Freehand and writes everything about the run to /run-data/run.
# Environment: TASK, TASK_COMMIT, MODEL, RUN, IMAGE, BASE_URL, LIMIT_SECONDS.
set -u
R=/run-data/run
mkdir -p "$R/work" "$R/.freehand"
cd "$R/work"
[ -s /task/files.tgz ] && tar -xzf /task/files.tgz
# The same settings as the Terminal of /pups; only the model differs.
export FREEHAND_HOME="$R/.freehand"
LIMITS=$(curl -fsS --max-time 10 "$BASE_URL/models" \
  | jq -c '[.data[]? | select(.max_model_len != null) | {key: .id, value: {context_window: .max_model_len}}] | from_entries')
[ -n "$LIMITS" ] || { echo "the model list could not be read" >&2; LIMITS='{}'; }
jq -n --arg url "$BASE_URL" --arg model "$MODEL" --argjson opts "$LIMITS" \
  '{provider: "openai-chat", api_base: $url, model: $model, auth: "none", model_catalog_url: null, model_options: $opts}' \
  > "$FREEHAND_HOME/config.json"

write_run() {  # ended exitCode endedAt seconds
  local meta
  meta=$(ls -t "$FREEHAND_HOME"/sessions/*/.state/meta.json 2>/dev/null | head -1)
  jq -n --arg task "$TASK" --arg commit "$TASK_COMMIT" --arg model "$MODEL" --argjson run "$RUN" --arg image "$IMAGE" \
    --arg freehand "$(freehand --version)" --arg java "$(java -version 2>&1 | sed -n 2p)" --argjson limit "$LIMIT_SECONDS" \
    --arg start "$START" --arg ended "$1" --argjson code "$2" --arg end "$3" --argjson seconds "$4" \
    --slurpfile meta "${meta:-/dev/null}" \
    '{task: $task, taskCommit: $commit, model: $model, run: $run, image: $image, freehand: $freehand, java: $java,
      limitSeconds: $limit, startedAt: $start, endedAt: $end, seconds: $seconds, ended: $ended, exitCode: $code,
      inputTokens: ($meta[0].input_tokens // null), outputTokens: ($meta[0].output_tokens // null),
      modelCalls: ($meta[0].model_calls // null), bashCalls: ($meta[0].bash_calls // null)}' > "$R/run.json.new" \
    && mv "$R/run.json.new" "$R/run.json"
}

START=$(TZ=JST-9 date -Is); T0=$(date +%s)
write_run running null "" null
timeout --signal=TERM --kill-after=20 "$LIMIT_SECONDS" freehand --json -p - < /task/prompt.md > "$R/events.jsonl" 2> "$R/stderr.txt"
CODE=$?
case $CODE in 0) ENDED=completed ;; 124|137) ENDED=time_limit ;; *) ENDED=error ;; esac
write_run "$ENDED" "$CODE" "$(TZ=JST-9 date -Is)" $(( $(date +%s) - T0 ))
echo "ended=$ENDED exit=$CODE"
