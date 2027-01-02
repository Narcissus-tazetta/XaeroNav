#!/usr/bin/env bash
# ./gradlew を実行し、依存の取得かMinecraftの逆コンパイルで落ちたときだけ、間隔を広げながら4回までやり直す。
#
# CIは数十ジョブが同時に依存を取りに行くので、Maven Central・Plugin Portal・各ローダーのmavenが
# 実在するjar/pomに404や接続リセットを返して落ちることがある（同じキャッシュのまま再実行すると通る）。
# コンパイルエラー・テスト失敗はやり直さない。
# GRADLE_CENTRAL_MIRROR=trueなら初回だけMaven Centralをミラーへ向け替え、やり直しは本家から取る。
set -uo pipefail

mavenizer="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/minecraftforge/forgegradle/mavenizer/caches"
pauses=(${GRADLE_RETRY_PAUSES:-15 30 60 120})

# Gradle自身の取得の失敗。Gradleは「見つからなかった」結果もキャッシュするので、--refresh-dependencies でやり直す。
# 1.16.5のビルドは成功しても「Could not find class」を出すので、座標かファイル名が続くものだけを見る
gradle_fetch="Could not (resolve|GET|HEAD|download)|Could not find [^ ]*[.:]|was not found in any of the following sources|Failed to download|Connection reset|(Read|Connect) timed out|Received status code (429|5[0-9]{2})"
# Gradleの外で動くツールの失敗。ForgeGradleのMavenizerは1ファイル5秒で諦め、自分ではやり直さない（NeoFormの
# ツールも同じ）。取れたファイルは残るので、やり直すたびに続きから進む
tool_fetch="(HttpTimeout|HttpConnectTimeout|Connect|Socket|SocketTimeout|EOF|Zip)Exception|FileNotFoundException: (Returned 404: )?https?://"

# Mavenizerの逆コンパイルは同じ入力でもまれに壊れたソースを出し、Minecraftの再コンパイルが落ちる。壊れたソースは
# 保存されて使い回されるので、消してから作り直す
broken_decompile="Javac failed to execute!"

# Mavenizerは途中で切れたファイルも取得済みとして残し、次からはそれを読んで落ち続ける
remove_broken_forge_downloads() {
  local dir="$mavenizer/maven"
  [ -d "$dir" ] || return 0
  find "$dir" -type f \( -name '*.jar' -o -name '*.zip' \) -print0 | while IFS= read -r -d '' file; do
    if ! unzip -tqq "$file" > /dev/null 2>&1; then
      echo "壊れた取得物を消す: $file"
      rm -f "$file" "$file".*
    fi
  done
}

extra=()
if [ "${GRADLE_CENTRAL_MIRROR:-}" = "true" ]; then
  extra=(--init-script "$(cd "$(dirname "$0")/.." && pwd)/gradle/central-mirror.init.gradle")
fi

log=$(mktemp)
for ((attempt = 0; ; attempt++)); do
  ./gradlew ${extra[@]+"${extra[@]}"} "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  if [ "$status" -eq 0 ]; then
    exit 0
  fi

  reason="依存の取得で失敗した"
  if grep -qF "$broken_decompile" "$log"; then
    reason="Minecraftの逆コンパイルの結果が壊れていた"
    extra=()
    rm -rf "$mavenizer/forge"
  elif grep -qE "$tool_fetch" "$log"; then
    extra=()
    remove_broken_forge_downloads
  elif grep -qE "$gradle_fetch" "$log"; then
    extra=(--refresh-dependencies)
  else
    exit "$status"
  fi

  if [ "$attempt" -ge "${#pauses[@]}" ]; then
    echo "::error::$reason（$((attempt + 1))回目）。配布元の不調なら、時間を置いて失敗したジョブだけをやり直せば通る"
    exit "$status"
  fi
  echo "::warning::$reason。${pauses[$attempt]}秒後にやり直す（$((attempt + 1))/${#pauses[@]}）"
  sleep "${pauses[$attempt]}"
done
