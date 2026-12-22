#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
MODULE_RUNNER="$ROOT_DIR/.github/scripts/run-gradle-module-checks.sh"
RECOVERY_RUNNER="$ROOT_DIR/dev-tools/validation/run-gradle-with-dependency-recovery.sh"
COMPOSE_JARS="$ROOT_DIR/dev-tools/build-compose-service-jars.sh"
COMPILE_FAILURE_COLLECTOR="$ROOT_DIR/dev-tools/validation/collect-gradle-compile-failure.py"
COMPILE_FAILURE_INIT="$ROOT_DIR/dev-tools/validation/compile-failure-facts.init.gradle"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf -- "$TEMP_DIR"' EXIT

fail() {
  echo "Gradle dependency-recovery contract: $*" >&2
  if [[ -f "${CASE_DIR:-}/output" ]]; then
    tail -n 80 "$CASE_DIR/output" >&2
  fi
  exit 1
}

new_case() {
  CASE_DIR="$TEMP_DIR/$1"
  mkdir -p "$CASE_DIR/bin" "$CASE_DIR/.github/scripts" "$CASE_DIR/dev-tools/validation"
  cp "$MODULE_RUNNER" "$CASE_DIR/.github/scripts/run-gradle-module-checks.sh"
  cp "$RECOVERY_RUNNER" "$CASE_DIR/dev-tools/validation/run-gradle-with-dependency-recovery.sh"
  cp "$COMPILE_FAILURE_COLLECTOR" "$CASE_DIR/dev-tools/validation/collect-gradle-compile-failure.py"
  cp "$COMPILE_FAILURE_INIT" "$CASE_DIR/dev-tools/validation/compile-failure-facts.init.gradle"
  cp "$COMPOSE_JARS" "$CASE_DIR/dev-tools/build-compose-service-jars.sh"
  cat > "$CASE_DIR/dev-tools/validation/run-locked-gradle.sh" <<'LOCKED'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "${FAKE_LOCK_CALL_LOG:?}"
exec ./gradlew "$@"
LOCKED
  chmod +x "$CASE_DIR/dev-tools/validation/run-locked-gradle.sh"
  cat > "$CASE_DIR/bin/sleep" <<'SLEEP'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "${FAKE_SLEEP_LOG:?}"
SLEEP
  chmod +x "$CASE_DIR/bin/sleep"
  : > "$CASE_DIR/calls"
  : > "$CASE_DIR/diagnostic-calls"
  : > "$CASE_DIR/locked-calls"
  : > "$CASE_DIR/sleeps"
}

write_wrapper() {
  local body="$1"
  cat > "$CASE_DIR/gradlew" <<EOF_WRAPPER
#!/usr/bin/env bash
set -euo pipefail
if [[ " \$* " =~ [[:space:]]:[a-z0-9]+(-[a-z0-9]+)*:firemudCompileFailureFacts[[:space:]] ]]; then
  printf '%s\n' "\$*" >> "\$FAKE_DIAGNOSTIC_CALL_LOG"
  echo 'FIREMUD_COMPILE_FACTS={"attribution":"fixture-only"}'
  exit 0
fi
printf '%s\\n' "\$*" >> "\$FAKE_CALL_LOG"
call_count=\$(wc -l < "\$FAKE_CALL_LOG")
$body
EOF_WRAPPER
  chmod +x "$CASE_DIR/gradlew"
}

# shellcheck disable=SC2030,SC2031
run_case() {
  local module="$1"
  local expected_status="$2"
  shift 2
  local -a command=(bash ./.github/scripts/run-gradle-module-checks.sh "$module")
  if [[ "$module" == :compileBufGeneratedJava ]]; then
    command=(bash ./dev-tools/validation/run-gradle-with-dependency-recovery.sh --runner ./gradlew -- compileBufGeneratedJava "$@")
  fi
  local actual_status=0
  if (
    cd "$CASE_DIR"
    export CASE_DIR
    export FAKE_CALL_LOG="$CASE_DIR/calls"
    export FAKE_DIAGNOSTIC_CALL_LOG="$CASE_DIR/diagnostic-calls"
    export FAKE_LOCK_CALL_LOG="$CASE_DIR/locked-calls"
    export FAKE_SLEEP_LOG="$CASE_DIR/sleeps"
    export PATH="$CASE_DIR/bin:$PATH"
    "${command[@]}" > "$CASE_DIR/output" 2>&1
  ); then
    actual_status=0
  else
    actual_status=$?
  fi
  [[ "$actual_status" -eq "$expected_status" ]] || fail "$CASE_DIR expected exit $expected_status, got $actual_status"
}

# shellcheck disable=SC2030,SC2031
run_compose_case() {
  local expected_status="$1"
  local actual_status=0
  if (
    cd "$CASE_DIR"
    export CASE_DIR
    export FAKE_CALL_LOG="$CASE_DIR/calls"
    export FAKE_DIAGNOSTIC_CALL_LOG="$CASE_DIR/diagnostic-calls"
    export FAKE_LOCK_CALL_LOG="$CASE_DIR/locked-calls"
    export FAKE_SLEEP_LOG="$CASE_DIR/sleeps"
    export PATH="$CASE_DIR/bin:$PATH"
    bash ./dev-tools/build-compose-service-jars.sh > "$CASE_DIR/output" 2>&1
  ); then
    actual_status=0
  else
    actual_status=$?
  fi
  [[ "$actual_status" -eq "$expected_status" ]] || fail "$CASE_DIR expected compose exit $expected_status, got $actual_status"
}

assert_call_count() {
  local expected="$1"
  local actual
  actual="$(wc -l < "$CASE_DIR/calls")"
  [[ "$actual" -eq "$expected" ]] || fail "$CASE_DIR expected $expected Gradle call(s), got $actual"
}

assert_rate_limit_delay() {
  local delay
  delay="$(cat "$CASE_DIR/sleeps")"
  [[ "$delay" =~ ^(1[5-9]|2[0-9]|30)$ ]] || fail "expected a single 15-30 second HTTP 429 delay, got '$delay'"
}

assert_diagnostic_count() {
  local expected="$1"
  local actual
  actual="$(wc -l < "$CASE_DIR/diagnostic-calls")"
  [[ "$actual" -eq "$expected" ]] || fail "$CASE_DIR expected $expected diagnostic facts invocation(s), got $actual"
}

assert_call() {
  local line="$1"
  local expected="$2"
  local actual
  actual="$(sed -n "${line}p" "$CASE_DIR/calls")"
  [[ "$actual" == "$expected" ]] || fail "$CASE_DIR Gradle call $line differed: $actual"
}

assert_output_contains() {
  local expected="$1"
  grep -Fq -- "$expected" "$CASE_DIR/output" || fail "$CASE_DIR output omitted: $expected"
}

assert_no_retry() {
  if [[ " $GENERIC_429_CASES " == *" ${CASE_DIR##*/} "* ]]; then
    assert_generic_429_retries
    return
  fi
  assert_call_count 1
  [[ ! -s "$CASE_DIR/sleeps" ]] || fail "$CASE_DIR unexpectedly delayed before retry"
}

# A persistent pure Maven Central 429 gets two retries of the unchanged
# command, each after a growing back-off, and then keeps its failure.
assert_generic_429_retries() {
  local first second
  assert_call_count 3
  [[ "$(sort -u "$CASE_DIR/calls" | wc -l)" -eq 1 ]] || fail "$CASE_DIR changed the Gradle command for a throttling retry"
  [[ "$(wc -l < "$CASE_DIR/sleeps")" -eq 2 ]] || fail "$CASE_DIR expected two throttling back-offs"
  first="$(sed -n 1p "$CASE_DIR/sleeps")"
  second="$(sed -n 2p "$CASE_DIR/sleeps")"
  [[ "$first" =~ ^(1[5-9]|2[0-9]|30)$ && "$second" =~ ^(3[0-9]|[45][0-9]|60)$ ]] ||
    fail "$CASE_DIR expected 15-30 then 30-60 second back-offs, got '$first' '$second'"
  assert_output_contains "Recognized Maven Central HTTP 429 throttling"
}

# Mutations of the exact 429 shapes below that remain pure Maven Central
# throttling (every response 429, every GET on Maven Central, each cause
# nested, no failed task or compile/test work) take the generic retry.
GENERIC_429_CASES="annotation-processor-maven-429-wrong-artifact annotation-processor-maven-429-truncated-chain
compile-classpath-429-wrong-module compile-classpath-429-unterminated-configuration compile-classpath-429-unrelated-guava-artifact
compile-classpath-pom-429-wrong-project compile-classpath-pom-429-wrong-extra-requester compile-classpath-pom-429-wrong-coordinate
compile-classpath-pom-429-wrong-pom compile-classpath-pom-429-malformed-path compile-classpath-pom-429-task-started
compile-classpath-disabled-repository-429-wrong-module compile-classpath-disabled-repository-429-wrong-coordinate
compile-classpath-disabled-repository-429-wrong-repository compile-classpath-disabled-repository-429-wrong-pom
compile-classpath-disabled-repository-429-missing-duplicate
annotation-processor-disabled-repository-429-wrong-resolver annotation-processor-disabled-repository-429-wrong-project
annotation-processor-disabled-repository-429-other-coordinate annotation-processor-disabled-repository-429-wrong-pom
annotation-processor-disabled-repository-429-wrong-summary annotation-processor-disabled-repository-429-task-started
cold-jars-buildsrc-invalid-owner cold-jars-buildsrc-invalid-configuration cold-jars-buildsrc-wrong-jar
cold-jars-buf-invalid-owner cold-jars-buf-invalid-configuration cold-jars-buf-wrong-jar
cold-jars-checkstyle-invalid-owner cold-jars-checkstyle-invalid-configuration cold-jars-checkstyle-wrong-jar
cold-jars-checkstyle-wrong-field cold-jars-checkstyle-wrong-type cold-jars-checkstyle-wrong-classifier
cold-jars-checkstyle-wrong-classifier-coordinate"
GENERIC_429_CASES="${GENERIC_429_CASES//$'\n'/ }"

# The successful cache path keeps the full-check invocation unchanged and does
# not ask repositories to revalidate every dependency.
new_case normal-success
write_wrapper 'echo "> Task :buildSrc:compileKotlin FROM-CACHE"; echo "normal-complete"; exit 0'
run_case common-web-support 0
assert_call_count 1
assert_call 1 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :common-web-support:check -PfullCheck --profile --info --console=plain"
[[ ! -s "$CASE_DIR/sleeps" ]] || fail "normal success slept"

# Match the retained Netty failure shape: cached buildSrc compilation is not a
# substantive module compile/test, while the classpath fetch reset is retryable.
new_case netty-reset
# Generated wrapper code intentionally expands these references at execution.
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat <<"LOG"
> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED
> Task :buildSrc:compileKotlin FROM-CACHE
> Task :buildSrc:compileJava NO-SOURCE
> Task :buildSrc:compileGroovy NO-SOURCE
> Task :buildSrc:pluginDescriptors
> Task :buildSrc:processResources
> Task :buildSrc:classes
> Task :buildSrc:jar
FAILURE: Build failed with an exception.

* What went wrong:
1 problem was found storing the configuration cache.
- Task `:load-testing:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type '\''org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'\''

See the complete report at file:///tmp/firemud-gradle/build/reports/configuration-cache/55dsxnjhf0f7e758w7006zyz/3tzsi60zc8z4y1sxqe2cppdh9/configuration-cache-report.html

[Incubating] Problems report is available at: file:///tmp/firemud-gradle/build/reports/problems/problems-report.html

Deprecated Gradle features were used in this build, making it incompatible with Gradle 10.

You can use '\''--warning-mode all'\'' to show the individual deprecation warnings and determine if they come from your own scripts or plugins.

For more on this, please refer to https://docs.gradle.org/9.8.1/userguide/command_line_interface.html#sec:command_line_warnings in the Gradle documentation.
4 actionable tasks: 3 executed, 1 from cache
Configuration cache state could not be cached: field `classpath` of task `:load-testing:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type '\''org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'\''
> Could not resolve all files for configuration '\'':load-testing:compileClasspath'\''.
   > Could not resolve io.netty:netty-codec-socks:4.2.18.Final.
     Required by:
         project '\'':load-testing'\'' > org.springframework.boot:spring-boot-dependencies:4.1.1
      > Could not resolve io.netty:netty-codec-socks:4.2.18.Final.
         > Could not get resource '\''https://repo.maven.apache.org/maven2/io/netty/netty-codec-socks/4.2.18.Final/netty-codec-socks-4.2.18.Final.pom'\''.
            > Could not GET '\''https://repo.maven.apache.org/maven2/io/netty/netty-codec-socks/4.2.18.Final/netty-codec-socks-4.2.18.Final.pom'\''.
               > Got socket exception during request. It might be caused by SSL misconfiguration
                  > Connection reset
> There are 3 more failures with identical causes.

* Try:
> Run with --stacktrace option to get the stack trace.
BUILD FAILED in 48s
LOG
  exit 1
fi
echo "refresh-complete"; exit 0'
run_case load-testing 0
assert_call_count 2
assert_call 1 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :load-testing:check -PfullCheck --profile --info --console=plain"
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :load-testing:check -PfullCheck --profile --info --console=plain"
[[ "$(cat "$CASE_DIR/sleeps")" == 2 ]] || fail "connection reset did not use one short delay"
assert_output_contains "Connection reset"
assert_output_contains "refresh-complete"

new_case netty-reset-conflicting-cache-task
sed '/^- Task /s/:load-testing:compileJava/:account-service:compileJava/' \
  "$TEMP_DIR/netty-reset/gradlew" > "$CASE_DIR/gradlew"
# Match Gradle's literal backtick-delimited task name.
# shellcheck disable=SC2016
grep -Fq -- '- Task `:account-service:compileJava`' "$CASE_DIR/gradlew" ||
  fail "conflicting Netty fixture must change the emitted task attribution"
chmod +x "$CASE_DIR/gradlew"
run_case load-testing 1
assert_no_retry

# Preserve the c515-style pinned missing-artifact recovery path without
# claiming the miss is stale: a passing refreshed full check is still required.
new_case absent-pinned-artifact
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat <<"LOG"
> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED
> Task :buildSrc:pluginDescriptors
> Task :buildSrc:processResources
> Task :buildSrc:compileKotlin
> Task :buildSrc:compileJava NO-SOURCE
> Task :buildSrc:compileGroovy NO-SOURCE
> Task :buildSrc:classes
> Task :buildSrc:jar
FAILURE: Build failed with an exception.

* What went wrong:
Configuration cache state could not be cached: field `classpath` of task `:common-data-runtime:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type '\''org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'\''
> Could not resolve all files for configuration '\'':common-data-runtime:compileClasspath'\''.
   > Could not find spring-boot-starter-jdbc-4.1.1.jar (org.springframework.boot:spring-boot-starter-jdbc:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-jdbc/4.1.1/spring-boot-starter-jdbc-4.1.1.jar
   > Could not find spring-boot-starter-data-redis-4.1.1.jar (org.springframework.boot:spring-boot-starter-data-redis:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-data-redis/4.1.1/spring-boot-starter-data-redis-4.1.1.jar
   > Could not find spring-boot-jdbc-4.1.1.jar (org.springframework.boot:spring-boot-jdbc:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-jdbc/4.1.1/spring-boot-jdbc-4.1.1.jar
   > Could not find spring-boot-data-redis-4.1.1.jar (org.springframework.boot:spring-boot-data-redis:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-data-redis/4.1.1/spring-boot-data-redis-4.1.1.jar
   > Could not find spring-boot-sql-4.1.1.jar (org.springframework.boot:spring-boot-sql:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-sql/4.1.1/spring-boot-sql-4.1.1.jar
   > Could not find spring-boot-transaction-4.1.1.jar (org.springframework.boot:spring-boot-transaction:4.1.1).

     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-transaction/4.1.1/spring-boot-transaction-4.1.1.jar
   > Could not find spring-boot-data-commons-4.1.1.jar (org.springframework.boot:spring-boot-data-commons:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-data-commons/4.1.1/spring-boot-data-commons-4.1.1.jar
   > Could not find spring-boot-persistence-4.1.1.jar (org.springframework.boot:spring-boot-persistence:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-persistence/4.1.1/spring-boot-persistence-4.1.1.jar
   > Could not find spring-data-redis-4.1.1.jar (org.springframework.data:spring-data-redis:4.1.1).
1 problem was found storing the configuration cache.
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-redis/4.1.1/spring-data-redis-4.1.1.jar
   > Could not find spring-data-keyvalue-4.1.1.jar (org.springframework.data:spring-data-keyvalue:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-keyvalue/4.1.1/spring-data-keyvalue-4.1.1.jar
   > Could not find spring-context-support-7.0.9.jar (org.springframework:spring-context-support:7.0.9).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/spring-context-support/7.0.9/spring-context-support-7.0.9.jar
   > Could not find lettuce-core-7.5.2.RELEASE.jar (io.lettuce:lettuce-core:7.5.2.RELEASE).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/io/lettuce/lettuce-core/7.5.2.RELEASE/lettuce-core-7.5.2.RELEASE.jar
   > Could not find spring-data-commons-4.1.1.jar (org.springframework.data:spring-data-commons:4.1.1).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-commons/4.1.1/spring-data-commons-4.1.1.jar
   > Could not find spring-messaging-7.0.9.jar (org.springframework:spring-messaging:7.0.9).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/spring-messaging/7.0.9/spring-messaging-7.0.9.jar
   > Could not find spring-jdbc-7.0.9.jar (org.springframework:spring-jdbc:7.0.9).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/spring-jdbc/7.0.9/spring-jdbc-7.0.9.jar
   > Could not find spring-tx-7.0.9.jar (org.springframework:spring-tx:7.0.9).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/spring-tx/7.0.9/spring-tx-7.0.9.jar
- Task `:common-data-runtime:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type '\''org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'\''
   > Could not find spring-oxm-7.0.9.jar (org.springframework:spring-oxm:7.0.9).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/springframework/spring-oxm/7.0.9/spring-oxm-7.0.9.jar
   > Could not find HikariCP-7.0.2.jar (com.zaxxer:HikariCP:7.0.2).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/com/zaxxer/HikariCP/7.0.2/HikariCP-7.0.2.jar
   > Could not find redis-authx-core-0.1.1-beta2.jar (redis.clients.authentication:redis-authx-core:0.1.1-beta2).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/redis/clients/authentication/redis-authx-core/0.1.1-beta2/redis-authx-core-0.1.1-beta2.jar

* Try:
> Run with --stacktrace option to get the stack trace.
BUILD FAILED in 4s
LOG
  exit 1
fi
echo "refreshed-pinned-artifact-resolved"; exit 0'
run_case account-service 0
assert_call_count 2
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :account-service:check -PfullCheck --profile --info --console=plain"
[[ "$(cat "$CASE_DIR/sleeps")" == 0 ]] || fail "cached absence added a transient-error delay"
assert_output_contains "Could not find spring-boot-starter-jdbc-4.1.1.jar (org.springframework.boot:spring-boot-starter-jdbc:4.1.1)."
assert_output_contains "refreshed-pinned-artifact-resolved"

# The captured Account failure is a pre-execution JavaExec classpath resolution
# failure wrapped by Gradle's configuration-cache serializer. It may refresh
# only when the wrapper task and jooqCodegen configuration identify the same
# module and the complete fatal cause contains only repository-resolution data.
write_jooq_captured_cause() {
  cat > "$CASE_DIR/jooq-cause.log" <<'LOG'
FAILURE: Build failed with an exception.

* What went wrong:
Configuration cache state could not be cached: field `classpath` of `org.gradle.process.internal.DefaultJavaExecSpec_Decorated` bean found in field `javaExecSpec` of task `:account-service:generateJooq` of type `org.gradle.api.tasks.JavaExec`: error writing value of type 'org.gradle.api.internal.file.collections.DefaultConfigurableFileCollection'
> Could not resolve all files for configuration ':account-service:jooqCodegen'.
> Could not find jooq-codegen-3.21.9.jar (org.jooq:jooq-codegen:3.21.9).
Searched in the following locations:
https://repo.maven.apache.org/maven2/org/jooq/jooq-codegen/3.21.9/jooq-codegen-3.21.9.jar
> Could not find jooq-meta-extensions-3.21.9.jar (org.jooq:jooq-meta-extensions:3.21.9).
Searched in the following locations:
https://repo.maven.apache.org/maven2/org/jooq/jooq-meta-extensions/3.21.9/jooq-meta-extensions-3.21.9.jar
> Could not find jooq-meta-3.21.9.jar (org.jooq:jooq-meta:3.21.9).
Searched in the following locations:
https://repo.maven.apache.org/maven2/org/jooq/jooq-meta/3.21.9/jooq-meta-3.21.9.jar
> Could not find jooq-3.21.9.jar (org.jooq:jooq:3.21.9).
Searched in the following locations:
https://repo.maven.apache.org/maven2/org/jooq/jooq/3.21.9/jooq-3.21.9.jar
> Could not find h2-2.4.240.jar (com.h2database:h2:2.4.240).
Searched in the following locations:
https://repo.maven.apache.org/maven2/com/h2database/h2/2.4.240/h2-2.4.240.jar
> Could not find r2dbc-spi-1.0.0.RELEASE.jar (io.r2dbc:r2dbc-spi:1.0.0.RELEASE).
Searched in the following locations:
https://repo.maven.apache.org/maven2/io/r2dbc/r2dbc-spi/1.0.0.RELEASE/r2dbc-spi-1.0.0.RELEASE.jar
> Could not find jakarta.xml.bind-api-4.0.2.jar (jakarta.xml.bind:jakarta.xml.bind-api:4.0.2).
Searched in the following locations:
https://repo.maven.apache.org/maven2/jakarta/xml/bind/jakarta.xml.bind-api/4.0.2/jakarta.xml.bind-api-4.0.2.jar
> Could not find reactive-streams-1.0.3.jar (org.reactivestreams:reactive-streams:1.0.3).
Searched in the following locations:
https://repo.maven.apache.org/maven2/org/reactivestreams/reactive-streams/1.0.3/reactive-streams-1.0.3.jar
> Could not find jakarta.activation-api-2.1.3.jar (jakarta.activation:jakarta.activation-api:2.1.3).
Searched in the following locations:
https://repo.maven.apache.org/maven2/jakarta/activation/jakarta.activation-api/2.1.3/jakarta.activation-api-2.1.3.jar

* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

write_jooq_wrapper() {
  local progress_line="$1"
  write_wrapper "if [[ \"\$call_count\" -eq 1 ]]; then
  if [[ -n '$progress_line' ]]; then printf '%s\\n' '$progress_line'; fi
  cat '$CASE_DIR/jooq-cause.log'
  exit 1
fi
echo refreshed-captured-jooq-resolution; exit 0"
}

new_case captured-jooq-codegen-resolution
write_jooq_captured_cause
write_jooq_wrapper ''
run_case account-service 0
assert_call_count 2
assert_call 1 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :account-service:check -PfullCheck --profile --info --console=plain"
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :account-service:check -PfullCheck --profile --info --console=plain"
[[ "$(cat "$CASE_DIR/sleeps")" == 0 ]] || fail "captured jOOQ artifact miss added a transient-error delay"
assert_output_contains "Configuration cache state could not be cached: field \`classpath\` of \`org.gradle.process.internal.DefaultJavaExecSpec_Decorated\`"
assert_output_contains "refreshed-captured-jooq-resolution"

# Gradle 9.9 can fail before source compilation while resolving inputs for the
# protobuf plugin's registered extraction task or while serializing a forked
# compiler's annotation processor path. Both shapes refresh once only when
# task, module, and configuration agree.
new_case protobuf-include-proto-resolution
cat > "$CASE_DIR/cause.log" <<'LOG'
> Task :account-service:extractIncludeProto
> Task :account-service:extractIncludeProto FAILED
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task ':account-service:extractIncludeProto' (registered by plugin 'com.google.protobuf').
> Could not resolve all files for configuration ':account-service:compileProtoPath'.
   > Could not find lombok-1.18.48.jar (org.projectlombok:lombok:1.18.48).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/projectlombok/lombok/1.18.48/lombok-1.18.48.jar
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; echo refreshed-protobuf-include-proto; exit 0'
run_case account-service 0
assert_call_count 2
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :account-service:check -PfullCheck --profile --info --console=plain"
assert_output_contains "registered by plugin 'com.google.protobuf'"
assert_output_contains "refreshed-protobuf-include-proto"

new_case annotation-processor-path-resolution
cat > "$CASE_DIR/cause.log" <<'LOG'
FAILURE: Build failed with an exception.
* What went wrong:
Configuration cache state could not be cached: field `annotationProcessorPath` of `org.gradle.api.tasks.compile.CompileOptions_Decorated` bean found in captured state from method `org.gradle.api.internal.tasks.compile.CompilerForkUtils.doNotCacheIfForkingViaExecutable$f0a6ff5d` of lambda of type `org.gradle.api.internal.lambdas.SerializableLambdas$SerializableSpec` returning `boolean` found in field `spec` of `org.gradle.api.internal.tasks.execution.SelfDescribingSpec` bean found in doNotCacheIf specs of task `:common-platform-core:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultLegacyConfiguration'
> Could not resolve all files for configuration ':common-platform-core:annotationProcessor'.
   > Could not find lombok-1.18.48.jar (org.projectlombok:lombok:1.18.48).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/projectlombok/lombok/1.18.48/lombok-1.18.48.jar
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; echo refreshed-annotation-processors; exit 0'
run_case common-platform-core 0
assert_call_count 2
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :common-platform-core:check -PfullCheck --profile --info --console=plain"
assert_output_contains "field \`annotationProcessorPath\`"
assert_output_contains "refreshed-annotation-processors"

write_annotation_processor_429_cause() {
  sed '/^> Could not resolve all files/q' "$TEMP_DIR/annotation-processor-path-resolution/cause.log" > "$CASE_DIR/cause.log"
  cat >> "$CASE_DIR/cause.log" <<'LOG'
   > Could not download lombok-1.18.48.jar (org.projectlombok:lombok:1.18.48)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/projectlombok/lombok/1.18.48/lombok-1.18.48.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/projectlombok/lombok/1.18.48/lombok-1.18.48.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download spring-boot-configuration-processor-4.2.0.jar (org.springframework.boot:spring-boot-configuration-processor:4.2.0)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-configuration-processor/4.2.0/spring-boot-configuration-processor-4.2.0.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-configuration-processor/4.2.0/spring-boot-configuration-processor-4.2.0.jar'.
            > Received status code 429 from server: Too Many Requests
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

new_case annotation-processor-maven-429
write_annotation_processor_429_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; echo refreshed-annotation-processors; exit 0'
run_case common-platform-core 0
assert_call_count 2
assert_call 2 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :common-platform-core:check -PfullCheck --profile --info --console=plain"
assert_rate_limit_delay

for mutation in auth wrong-origin wrong-artifact truncated-chain extra-coordinate compile-started; do
  new_case "annotation-processor-maven-429-$mutation"
  write_annotation_processor_429_cause
  case "$mutation" in
    auth) sed -i '0,/429 from server: Too Many Requests/s//403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
    wrong-origin) sed -i 's/repo.maven.apache.org/repository.invalid/g' "$CASE_DIR/cause.log" ;;
    wrong-artifact) sed -i '/Could not GET/s/lombok-1.18.48.jar/lombok-1.18.46.jar/' "$CASE_DIR/cause.log" ;;
    truncated-chain) sed -i '0,/> Could not GET/{/> Could not GET/d;}' "$CASE_DIR/cause.log" ;;
    extra-coordinate) sed -i '/^[*] Try:/i > Could not resolve com.example:other-processor:1.0.' "$CASE_DIR/cause.log" ;;
    compile-started) sed -i '1i > Task :common-platform-core:compileJava FAILED' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case common-platform-core 1
  assert_no_retry
done

# Gradle 9.9 can wrap compileClasspath Maven Central 429 downloads in the
# JavaCompile.classpath configuration-cache serialization failure.
write_compile_classpath_429_cause() {
  cat > "$CASE_DIR/cause.log" <<'LOG'
FAILURE: Build failed with an exception.

* What went wrong:
Configuration cache state could not be cached: field `classpath` of task `:account-service:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'
> Could not resolve all files for configuration ':account-service:compileClasspath'.
   > Could not download guava-33.6.0-jre.jar (com.google.guava:guava:33.6.0-android)
      > Could not get resource 'https://repo.maven.apache.org/maven2/com/google/guava/guava/33.6.0-jre/guava-33.6.0-jre.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/com/google/guava/guava/33.6.0-jre/guava-33.6.0-jre.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download spring-data-commons-4.1.0.jar (org.springframework.data:spring-data-commons:4.1.0)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-commons/4.1.0/spring-data-commons-4.1.0.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/data/spring-data-commons/4.1.0/spring-data-commons-4.1.0.jar'.
            > Received status code 429 from server: Too Many Requests
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

# The processor failure can surface an earlier Spring Boot metadata 429
# while Gradle reports Maven Central as disabled for the Lombok lookup.
write_disabled_processor_pom_429_cause() {
  sed '/^> Could not resolve all files/q' "$TEMP_DIR/annotation-processor-path-resolution/cause.log" > "$CASE_DIR/cause.log"
  cat >> "$CASE_DIR/cause.log" <<'LOG'
   > Could not resolve org.projectlombok:lombok:1.18.48.
     Required by:
         project ':common-platform-core'
      > Repository MavenRepo is disabled due to earlier error below:
         > Could not resolve org.springframework.boot:spring-boot-starter-validation:4.2.0.
            > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-validation/4.2.0/spring-boot-starter-validation-4.2.0.pom'.
               > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-validation/4.2.0/spring-boot-starter-validation-4.2.0.pom'.
                  > Received status code 429 from server: Too Many Requests
> There is 1 more failure with an identical cause.
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

new_case compile-classpath-429
write_compile_classpath_429_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; echo refreshed-compile-classpath; exit 0'
run_case account-service 0
assert_call_count 2
assert_rate_limit_delay
assert_call 2 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :account-service:check -PfullCheck --profile --info --console=plain"
assert_output_contains "refreshed-compile-classpath"

# The same-task cache summary entry inside the body is not an extra cause.
new_case compile-classpath-429-task-summary
write_compile_classpath_429_cause
sed -i "/^\* What went wrong:/a 1 problem was found storing the configuration cache.\\n- Task \`:account-service:compileJava\` of type \`org.gradle.api.tasks.compile.JavaCompile\`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'" "$CASE_DIR/cause.log"
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; echo refreshed-compile-classpath; exit 0'
run_case account-service 0
assert_call_count 2

for mutation in auth wrong-module unterminated-configuration compile-started unrelated-guava-artifact; do
  new_case "compile-classpath-429-$mutation"
  write_compile_classpath_429_cause
  case "$mutation" in
    auth) sed -i '0,/429 from server: Too Many Requests/s//403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
    wrong-module) sed -i 's/:account-service:compileClasspath/:common-platform-core:compileClasspath/' "$CASE_DIR/cause.log" ;;
    unterminated-configuration) sed -i "s/:account-service:compileClasspath'\./:account-service:compileClasspathX./" "$CASE_DIR/cause.log" ;;
    compile-started) sed -i '1i > Task :account-service:compileJava FAILED' "$CASE_DIR/cause.log" ;;
    unrelated-guava-artifact) sed -i 's/guava-33.6.0-jre.jar/guava-33.6.0-unrelated.jar/g' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case account-service 1
  assert_no_retry
done

# CI shape from #3520: a jOOQ codegen JAR behind a disabled repository whose
# earlier POM read was throttled, wrapped in a configuration-cache failure.
write_jooq_codegen_disabled_429_cause() {
  cat > "$CASE_DIR/cause.log" <<'LOG'
> Task :buildSrc:jar
FAILURE: Build failed with an exception.
* What went wrong:
Configuration cache state could not be cached: field `classpath` of `org.gradle.process.internal.DefaultJavaExecSpec_Decorated` bean found in field `javaExecSpec` of task `:account-service:generateJooq` of type `org.gradle.api.tasks.JavaExec`: error writing value of type 'org.gradle.api.internal.file.collections.DefaultConfigurableFileCollection'
> Could not resolve all files for configuration ':account-service:jooqCodegen'.
   > Could not download jooq-codegen-3.21.10.jar (org.jooq:jooq-codegen:3.21.10): Repository MavenRepo is disabled due to earlier error below:
      > Could not resolve org.springframework.boot:spring-boot-starter-mail:4.2.0.
         > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-mail/4.2.0/spring-boot-starter-mail-4.2.0.pom'.
            > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-mail/4.2.0/spring-boot-starter-mail-4.2.0.pom'.
               > Received status code 429 from server: Too Many Requests
> There are 8 more failures with identical causes.
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

new_case jooq-codegen-disabled-repository-429
write_jooq_codegen_disabled_429_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; exit 0'
run_case account-service 0
assert_call_count 2
assert_call 2 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :account-service:check -PfullCheck --profile --info --console=plain"
assert_rate_limit_delay
assert_output_contains "Recognized Maven Central HTTP 429 throttling"

for mutation in auth other-get-host other-resource-host bare-cause failed-task test-started; do
  new_case "jooq-codegen-disabled-repository-429-$mutation"
  write_jooq_codegen_disabled_429_cause
  case "$mutation" in
    auth) sed -i 's/429 from server: Too Many Requests/403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
    other-get-host) sed -i '/Could not GET/s/repo.maven.apache.org/repository.invalid/' "$CASE_DIR/cause.log" ;;
    other-resource-host) sed -i '/Could not get resource/s/repo.maven.apache.org/repository.invalid/' "$CASE_DIR/cause.log" ;;
    bare-cause) sed -i '/^[*] Try:/i > Could not resolve com.example:missing:1.0.' "$CASE_DIR/cause.log" ;;
    failed-task) sed -i '1i > Task :account-service:generateJooq FAILED' "$CASE_DIR/cause.log" ;;
    test-started) sed -i '1i > Task :account-service:test' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case account-service 1
  assert_no_retry
done

write_compile_classpath_pom_429_cause() {
  write_compile_classpath_429_cause
  sed -i '/^   > Could not download/,$d; s/:account-service:/:hosted-environment-identity-controller:/g' "$CASE_DIR/cause.log"
  cat >> "$CASE_DIR/cause.log" <<'LOG'
   > Could not resolve io.javaoperatorsdk:operator-framework-spring-boot-starter:6.8.0.
     Required by:
         project ':hosted-environment-identity-controller'
      > Could not resolve io.javaoperatorsdk:operator-framework-spring-boot-starter:6.8.0.
         > Could not get resource 'https://repo.maven.apache.org/maven2/io/javaoperatorsdk/operator-framework-spring-boot-starter/6.8.0/operator-framework-spring-boot-starter-6.8.0.pom'.
            > Could not GET 'https://repo.maven.apache.org/maven2/io/javaoperatorsdk/operator-framework-spring-boot-starter/6.8.0/operator-framework-spring-boot-starter-6.8.0.pom'.
               > Received status code 429 from server: Too Many Requests
   > Could not resolve io.fabric8:kubernetes-client:7.9.0.
     Required by:
         project ':hosted-environment-identity-controller'
      > Could not resolve io.fabric8:kubernetes-client:7.9.0.
         > Could not get resource 'https://repo.maven.apache.org/maven2/io/fabric8/kubernetes-client/7.9.0/kubernetes-client-7.9.0.pom'.
            > Could not GET 'https://repo.maven.apache.org/maven2/io/fabric8/kubernetes-client/7.9.0/kubernetes-client-7.9.0.pom'.
               > Received status code 429 from server: Too Many Requests
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

for requester in direct transitive multiple; do
  new_case "compile-classpath-pom-429-$requester"
  write_compile_classpath_pom_429_cause
  if [[ "$requester" == transitive ]]; then
    sed -i '/^         project /s/$/ > org.springframework.boot:spring-boot-dependencies:4.1.1/' "$CASE_DIR/cause.log"
  elif [[ "$requester" == multiple ]]; then
    sed -i '/^         project /{p;s/$/ > org.springframework.boot:spring-boot-dependencies:4.1.1/;}' "$CASE_DIR/cause.log"
  fi
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; exit 0'
  run_case hosted-environment-identity-controller 0
  assert_call_count 2
  assert_call 2 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :hosted-environment-identity-controller:check -PfullCheck --profile --info --console=plain"
  assert_rate_limit_delay
  assert_output_contains "with cached dependency metadata"
done

for mutation in auth wrong-project wrong-extra-requester wrong-coordinate wrong-origin wrong-pom missing-get malformed-path mixed-cause missing-coordinate compile-started task-started; do
  new_case "compile-classpath-pom-429-$mutation"
  write_compile_classpath_pom_429_cause
  case "$mutation" in
    auth) sed -i '0,/429 from server: Too Many Requests/s//403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
    wrong-project) sed -i '/Required by:/{n;s/identity-controller/identity-operator/;}' "$CASE_DIR/cause.log" ;;
    wrong-extra-requester) sed -i '/^         project /{p;s/identity-controller/identity-operator/;}' "$CASE_DIR/cause.log" ;;
    wrong-coordinate) sed -i '/^      > Could not resolve/s/client:7.9.0/client:7.8.0/' "$CASE_DIR/cause.log" ;;
    wrong-origin) sed -i 's/repo.maven.apache.org/repository.invalid/g' "$CASE_DIR/cause.log" ;;
    wrong-pom) sed -i '/Could not GET/s/client-7.9.0.pom/client-7.8.0.pom/' "$CASE_DIR/cause.log" ;;
    missing-get) sed -i '/Could not GET/d' "$CASE_DIR/cause.log" ;;
    malformed-path) sed -i '/^         project /s/$/ > not-a-coordinate/' "$CASE_DIR/cause.log" ;;
    mixed-cause) sed -i '/^[*] Try:/i > A second unrelated failure.' "$CASE_DIR/cause.log" ;;
    missing-coordinate) sed -i '/^[*] Try:/i > Could not find org.example:missing-lib:1.2.3.' "$CASE_DIR/cause.log" ;;
    compile-started) sed -i '1i > Task :hosted-environment-identity-controller:compileJava FAILED' "$CASE_DIR/cause.log" ;;
    task-started) sed -i '1i > Task :hosted-environment-identity-controller:processResources' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case hosted-environment-identity-controller 1
  assert_no_retry
done

# Maven Central can disable the repository and repeat the same exact failure
# once while Gradle serializes the Gateway compile classpath.
write_disabled_compile_classpath_pom_429_cause() {
  cat > "$CASE_DIR/cause.log" <<'LOG'
> Task :buildSrc:compileKotlin FROM-CACHE
> Task :buildSrc:jar
FAILURE: Build failed with an exception.

* What went wrong:
Configuration cache state could not be cached: field `classpath` of task `:spring-cloud-gateway:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'
> Could not resolve all files for configuration ':spring-cloud-gateway:compileClasspath'.
   > Could not resolve org.springframework.cloud:spring-cloud-starter-gateway-server-webflux:5.1.0.
     Required by:
         project ':spring-cloud-gateway'
      > Repository MavenRepo is disabled due to earlier error below:
         > Could not resolve org.springframework.cloud:spring-cloud-starter-gateway-server-webflux:5.1.0.
            > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/cloud/spring-cloud-starter-gateway-server-webflux/5.1.0/spring-cloud-starter-gateway-server-webflux-5.1.0.pom'.
               > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/cloud/spring-cloud-starter-gateway-server-webflux/5.1.0/spring-cloud-starter-gateway-server-webflux-5.1.0.pom'.
                  > Received status code 429 from server: Too Many Requests
> There is 1 more failure with an identical cause.

* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

for retry_status in 0 1; do
  new_case "compile-classpath-disabled-repository-429-retry-$retry_status"
  write_disabled_compile_classpath_pom_429_cause
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 || '"$retry_status"' -ne 0 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; exit 0'
  run_case spring-cloud-gateway "$retry_status"
  if [[ "$retry_status" -eq 0 ]]; then
    assert_call_count 2
    assert_rate_limit_delay
  else
    assert_generic_429_retries
  fi
  assert_call 1 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :spring-cloud-gateway:check -PfullCheck --profile --info --console=plain"
  assert_output_contains "with cached dependency metadata"
done

for mutation in wrong-module wrong-coordinate wrong-repository wrong-origin wrong-pom missing-duplicate extra-cause auth test-started; do
  new_case "compile-classpath-disabled-repository-429-$mutation"
  write_disabled_compile_classpath_pom_429_cause
  case "$mutation" in
    wrong-module) sed -i 's/:spring-cloud-gateway:compileClasspath/:account-service:compileClasspath/' "$CASE_DIR/cause.log" ;;
    wrong-coordinate) sed -i '/^         > Could not resolve/s/webflux:5.1.0/webflux:5.1.1/' "$CASE_DIR/cause.log" ;;
    wrong-repository) sed -i 's/Repository MavenRepo/Repository OtherRepo/' "$CASE_DIR/cause.log" ;;
    wrong-origin) sed -i 's/repo.maven.apache.org/repository.invalid/g' "$CASE_DIR/cause.log" ;;
    wrong-pom) sed -i '/Could not GET/s/webflux-5.1.0.pom/webflux-5.1.1.pom/' "$CASE_DIR/cause.log" ;;
    missing-duplicate) sed -i '/There is 1 more failure/d' "$CASE_DIR/cause.log" ;;
    extra-cause) sed -i '/^[*] Try:/i > A second unrelated failure.' "$CASE_DIR/cause.log" ;;
    auth) sed -i 's/429 from server: Too Many Requests/403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
    test-started) sed -i '1i > Task :spring-cloud-gateway:test FAILED' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case spring-cloud-gateway 1
  assert_no_retry
done

new_case annotation-processor-disabled-repository-429
write_disabled_processor_pom_429_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; exit 0'
run_case common-saga 0
assert_call_count 2
for attempt in 1 2; do
  assert_call "$attempt" "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :common-saga:check -PfullCheck --profile --info --console=plain"
done
assert_rate_limit_delay
assert_output_contains "with cached dependency metadata"

# CI also throttles the Spring Boot BOM POM behind the same disabled repository.
new_case annotation-processor-disabled-repository-429-bom
write_disabled_processor_pom_429_cause
sed -i 's/spring-boot-starter-validation/spring-boot-dependencies/g' "$CASE_DIR/cause.log"
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; exit 0'
run_case common-saga 0
assert_call_count 2
assert_output_contains "with cached dependency metadata"

for mutation in wrong-resolver wrong-project other-coordinate wrong-origin wrong-pom incomplete-chain auth wrong-summary mixed-cause task-started; do
  new_case "annotation-processor-disabled-repository-429-$mutation"
  write_disabled_processor_pom_429_cause
  case "$mutation" in
    wrong-resolver) sed -i 's/:common-platform-core:annotationProcessor/:common-saga:annotationProcessor/' "$CASE_DIR/cause.log" ;;
    wrong-project) sed -i "/project '/s/:common-platform-core/:common-saga/" "$CASE_DIR/cause.log" ;;
    other-coordinate) sed -i '/^ *> Could not resolve org.springframework/s/spring-boot-starter-validation/spring-boot-starter-web/' "$CASE_DIR/cause.log" ;;
    wrong-origin) sed -i 's/repo.maven.apache.org/repository.invalid/g' "$CASE_DIR/cause.log" ;;
    wrong-pom) sed -i '/Could not GET/s/-4\.2\.0\.pom/-4.2.1.pom/' "$CASE_DIR/cause.log" ;;
    incomplete-chain) sed -i '/Could not GET/d' "$CASE_DIR/cause.log" ;;
    auth) sed -i 's/429 from server: Too Many Requests/403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
    wrong-summary) sed -i 's/There is 1 more failure with an identical cause/There are 2 more failures with identical causes/' "$CASE_DIR/cause.log" ;;
    mixed-cause) sed -i '/^[*] Try:/i > Could not resolve com.example:other-processor:1.0.' "$CASE_DIR/cause.log" ;;
    task-started) sed -i '1i > Task :common-platform-core:generateJooq' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case common-saga 1
  assert_no_retry
done

# The common-test-support failure carries multiple Maven Central JAR chains
# under one test fixtures classpath root, before any fixture compilation.
write_test_fixtures_429_cause() {
  cat > "$CASE_DIR/cause.log" <<'LOG'
> Task :buildSrc:compileKotlin FROM-CACHE
FAILURE: Build failed with an exception.
* What went wrong:
Configuration cache state could not be cached: field `classpath` of task `:common-test-support:compileTestFixturesJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'
> Could not resolve all files for configuration ':common-test-support:testFixturesCompileClasspath'.
   > Could not download spring-grpc-spring-boot-starter-1.0.3.jar (org.springframework.grpc:spring-grpc-spring-boot-starter:1.0.3)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/grpc/spring-grpc-spring-boot-starter/1.0.3/spring-grpc-spring-boot-starter-1.0.3.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/grpc/spring-grpc-spring-boot-starter/1.0.3/spring-grpc-spring-boot-starter-1.0.3.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download spring-boot-starter-webflux-4.1.1.jar (org.springframework.boot:spring-boot-starter-webflux:4.1.1)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-webflux/4.1.1/spring-boot-starter-webflux-4.1.1.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-webflux/4.1.1/spring-boot-starter-webflux-4.1.1.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download netty-transport-native-epoll-4.2.20.Final-linux-x86_64.jar (io.netty:netty-transport-native-epoll:4.2.20.Final)
      > Could not get resource 'https://repo.maven.apache.org/maven2/io/netty/netty-transport-native-epoll/4.2.20.Final/netty-transport-native-epoll-4.2.20.Final-linux-x86_64.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/io/netty/netty-transport-native-epoll/4.2.20.Final/netty-transport-native-epoll-4.2.20.Final-linux-x86_64.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download guava-33.4.8-jre.jar (com.google.guava:guava:33.4.8-android)
      > Could not get resource 'https://repo.maven.apache.org/maven2/com/google/guava/guava/33.4.8-jre/guava-33.4.8-jre.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/com/google/guava/guava/33.4.8-jre/guava-33.4.8-jre.jar'.
            > Received status code 429 from server: Too Many Requests
[Incubating] Problems report is available at: file:///tmp/firemud-gradle/build/reports/problems/problems-report.html
* Try:
> Run with --stacktrace option to get the stack trace.
BUILD FAILED in 4s
LOG
}

write_test_fixtures_429_wrapper() {
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; echo refreshed-test-fixtures; exit 0'
}

for retry_after in absent 08; do
  new_case "test-fixtures-maven-429-$retry_after"
  write_test_fixtures_429_cause
  if [[ "$retry_after" != absent ]]; then
    sed -i "/^[*] Try:/i Retry-After: $retry_after" "$CASE_DIR/cause.log"
  fi
  write_test_fixtures_429_wrapper
  run_case common-test-support 0
  assert_call_count 2
  assert_call 1 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :common-test-support:check -PfullCheck --profile --info --console=plain"
  assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :common-test-support:check -PfullCheck --profile --info --console=plain"
  if [[ "$retry_after" == absent ]]; then
    assert_rate_limit_delay
  else
    [[ "$(cat "$CASE_DIR/sleeps")" == 8 ]] || fail "fixture HTTP 429 did not honor Retry-After"
  fi
  assert_output_contains "refreshed-test-fixtures"
done

for mutation in unknown wrong-module wrong-configuration extra-configuration wrong-type wrong-origin wrong-url wrong-filename \
  truncated-chain mixed-context compile-started test-failure altered-report long-retry-after; do
  new_case "test-fixtures-maven-429-$mutation"
  write_test_fixtures_429_cause
  case "$mutation" in
    unknown) sed -i '/^[*] Try:/i > Unknown repository policy failure' "$CASE_DIR/cause.log" ;;
    wrong-module) sed -i 's/:common-test-support:testFixturesCompileClasspath/:common-web-support:testFixturesCompileClasspath/' "$CASE_DIR/cause.log" ;;
    wrong-configuration) sed -i 's/:testFixturesCompileClasspath/:testCompileClasspath/' "$CASE_DIR/cause.log" ;;
    extra-configuration) sed -i "/^[*] Try:/i > Could not resolve all files for configuration ':common-test-support:testCompileClasspath'." "$CASE_DIR/cause.log" ;;
    wrong-type) sed -i 's/org\.gradle\.api\.tasks\.compile\.JavaCompile/example.JavaCompile/' "$CASE_DIR/cause.log" ;;
    wrong-origin) sed -i '/https:.*webflux/s/repo.maven.apache.org/repository.invalid/' "$CASE_DIR/cause.log" ;;
    wrong-url) sed -i '/Could not GET.*webflux/s/webflux-4.1.1.jar/webflux-4.1.0.jar/' "$CASE_DIR/cause.log" ;;
    wrong-filename) sed -i '/Could not download.*webflux/s/webflux-4\.1\.1\.jar/webflux-4.1.0.jar/' "$CASE_DIR/cause.log" ;;
    truncated-chain) sed -i '/Could not GET.*webflux/d' "$CASE_DIR/cause.log" ;;
    mixed-context) sed -i '/^[*] Try:/i Required by:\nproject :unrelated' "$CASE_DIR/cause.log" ;;
    compile-started) sed -i '1i > Task :common-test-support:compileTestFixturesJava FAILED' "$CASE_DIR/cause.log" ;;
    test-failure) sed -i '1i > Task :common-test-support:test FAILED' "$CASE_DIR/cause.log" ;;
    altered-report) sed -i '/^\[Incubating\]/s/$/ (additional failure)/' "$CASE_DIR/cause.log" ;;
    long-retry-after) sed -i '/^[*] Try:/i Retry-After: 31' "$CASE_DIR/cause.log" ;;
  esac
  write_test_fixtures_429_wrapper
  run_case common-test-support 1
  assert_no_retry
done

# Mismatched ownership, configuration, or another fatal cause must not retry.
for mutation in wrong-module wrong-configuration extra-cause compile-started; do
  new_case "protobuf-resolution-invalid-$mutation"
  cat > "$CASE_DIR/cause.log" <<'LOG'
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task ':account-service:extractIncludeProto' (registered by plugin 'com.google.protobuf').
> Could not resolve all files for configuration ':account-service:compileProtoPath'.
   > Could not find lombok-1.18.48.jar (org.projectlombok:lombok:1.18.48).
     Searched in the following locations:
         https://repo.maven.apache.org/maven2/org/projectlombok/lombok/1.18.48/lombok-1.18.48.jar
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
  case "$mutation" in
    wrong-module) sed -i 's/:account-service:extractIncludeProto/:world-management-service:extractIncludeProto/' "$CASE_DIR/cause.log" ;;
    wrong-configuration) sed -i 's/:account-service:compileProtoPath/:account-service:runtimeClasspath/' "$CASE_DIR/cause.log" ;;
    extra-cause) sed -i '/Could not resolve all files/a > Could not create task :unrelated:check due to invalid configuration.' "$CASE_DIR/cause.log" ;;
    compile-started) sed -i '1i > Task :account-service:compileJava FAILED' "$CASE_DIR/cause.log" ;;
  esac
  # shellcheck disable=SC2016
  write_wrapper 'cat "$CASE_DIR/cause.log"; exit 1'
  run_case account-service 1
  assert_no_retry
done

# PR 3252 retained a protoc connect timeout under a disabled MavenRepo and
# the existing pre-execution jOOQ configuration-cache wrapper.
write_jooq_protoc_timeout_cause() {
  cat > "$CASE_DIR/jooq-cause.log" <<'LOG'
8 problems were found storing the configuration cache, 4 of which seem unique.
- Task `:automation-scripting-service:generateIntegrationTestProto` of type `com.google.protobuf.gradle.GenerateProtoTask`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultLegacyConfiguration'
FAILURE: Build failed with an exception.
* What went wrong:
Configuration cache state could not be cached: field `classpath` of `org.gradle.process.internal.DefaultJavaExecSpec_Decorated` bean found in field `javaExecSpec` of task `:automation-scripting-service:generateJooq` of type `org.gradle.api.tasks.JavaExec`: error writing value of type 'org.gradle.api.internal.file.collections.DefaultConfigurableFileCollection'
> Could not resolve all files for configuration ':automation-scripting-service:jooqCodegen'.
   > Could not resolve org.jooq:jooq-codegen:3.21.9.
     Required by:
         project ':automation-scripting-service'
      > Repository MavenRepo is disabled due to earlier error below:
         > Could not resolve com.google.protobuf:protoc:4.36.2.
            > Could not get resource 'https://repo.maven.apache.org/maven2/com/google/protobuf/protoc/4.36.2/protoc-4.36.2.pom'.
               > Could not GET 'https://repo.maven.apache.org/maven2/com/google/protobuf/protoc/4.36.2/protoc-4.36.2.pom'.
                  > Connect to repo.maven.apache.org:443 [repo.maven.apache.org/104.18.19.12] failed: Connect timed out
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 2m 2s
LOG
}

new_case captured-jooq-protoc-timeout
write_jooq_protoc_timeout_cause
write_jooq_wrapper ''
run_case automation-scripting-service 0
assert_call_count 2
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :automation-scripting-service:check -PfullCheck --profile --info --console=plain"
[[ "$(cat "$CASE_DIR/sleeps")" == 2 ]] || fail "protoc connect timeout did not use one short delay"
assert_output_contains "Connect timed out"
assert_output_contains "refreshed-captured-jooq-resolution"

write_jooq_handshake_cause() {
  cat > "$CASE_DIR/jooq-cause.log" <<'LOG'
FAILURE: Build failed with an exception.

* What went wrong:
Configuration cache state could not be cached: field `classpath` of `org.gradle.process.internal.DefaultJavaExecSpec_Decorated` bean found in field `javaExecSpec` of task `:entity-management-service:generateJooq` of type `org.gradle.api.tasks.JavaExec`: error writing value of type 'org.gradle.api.internal.file.collections.DefaultConfigurableFileCollection'
> Could not resolve all files for configuration ':entity-management-service:jooqCodegen'.
   > Could not download jooq-codegen-3.21.9.jar (org.jooq:jooq-codegen:3.21.9)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/jooq/jooq-codegen/3.21.9/jooq-codegen-3.21.9.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/jooq/jooq-codegen/3.21.9/jooq-codegen-3.21.9.jar'.
            > The server may not support the client's requested TLS protocol versions: (TLSv1.2, TLSv1.3). You may need to configure the client to allow other protocols to be used. For more on this, please refer to https://docs.gradle.org/9.9.0/userguide/build_environment.html#sec:gradle_system_properties in the Gradle documentation.
               > Remote host terminated the handshake
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
}

new_case captured-jooq-maven-handshake
write_jooq_handshake_cause
write_jooq_wrapper ''
run_case game-session-service 0
assert_call_count 2
assert_call 2 "--refresh-dependencies --max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :game-session-service:check -PfullCheck --profile --info --console=plain"
[[ "$(cat "$CASE_DIR/sleeps")" == 2 ]] || fail "Maven handshake closure did not use one short delay"

for mutation in wrong-host certificate-error generation-started; do
  new_case "jooq-maven-handshake-invalid-$mutation"
  write_jooq_handshake_cause
  progress_line=""
  case "$mutation" in
    wrong-host) sed -i 's/repo.maven.apache.org/other.example.org/g' "$CASE_DIR/jooq-cause.log" ;;
    certificate-error) sed -i 's/Remote host terminated the handshake/PKIX path building failed/' "$CASE_DIR/jooq-cause.log" ;;
    generation-started) progress_line='> Task :entity-management-service:generateJooq' ;;
  esac
  write_jooq_wrapper "$progress_line"
  run_case game-session-service 1
  assert_no_retry
done

for mutation in repository configuration pin url host cache-family mixed unknown; do
  new_case "protoc-timeout-invalid-$mutation"
  write_jooq_protoc_timeout_cause
  case "$mutation" in
    repository) sed -i 's/Repository MavenRepo/Repository OtherRepo/' "$CASE_DIR/jooq-cause.log" ;;
    configuration) sed -i 's/:jooqCodegen/:runtimeClasspath/' "$CASE_DIR/jooq-cause.log" ;;
    pin) sed -i 's/:protoc:4.36.2\./:protoc:4.+./' "$CASE_DIR/jooq-cause.log" ;;
    url) sed -i 's@protoc/4.36.2/protoc-4.36.2.pom@protoc/4.36.3/protoc-4.36.3.pom@g' "$CASE_DIR/jooq-cause.log" ;;
    host) sed -i 's@repo.maven.apache.org@other.example.org@g' "$CASE_DIR/jooq-cause.log" ;;
    cache-family) sed -i 's/DefaultJavaExecSpec_Decorated/OtherJavaExecSpec/' "$CASE_DIR/jooq-cause.log" ;;
    mixed) sed -i '/^[*] Try:/i > Received status code 403 from server: Forbidden' "$CASE_DIR/jooq-cause.log" ;;
    unknown) sed -i '/^[*] Try:/i > Unknown repository policy failure' "$CASE_DIR/jooq-cause.log" ;;
  esac
  write_jooq_wrapper ''
  run_case automation-scripting-service 1
  assert_no_retry
done

for status in 401 403 409; do
  new_case "protoc-http-$status"
  write_jooq_protoc_timeout_cause
  sed -i "s/> Connect to .*failed: Connect timed out/> Received status code $status from server: Rejected/" "$CASE_DIR/jooq-cause.log"
  write_jooq_wrapper ''
  run_case automation-scripting-service 1
  assert_no_retry
done

for progress in '> Task :automation-scripting-service:generateJooq' '> Task :automation-scripting-service:compileJava' '> Task :automation-scripting-service:test' 'Compilation failed'; do
  new_case "protoc-timeout-progress-${progress//[^[:alnum:]]/}"
  write_jooq_protoc_timeout_cause
  write_jooq_wrapper "$progress"
  run_case automation-scripting-service 1
  assert_no_retry
done

new_case protoc-timeout-refresh-failure
write_jooq_protoc_timeout_cause
# shellcheck disable=SC2016
write_wrapper 'cat "$CASE_DIR/jooq-cause.log"
if [[ "$call_count" -eq 1 ]]; then exit 1; fi
exit 23'
run_case automation-scripting-service 23
assert_call_count 2
[[ "$(cat "$CASE_DIR/sleeps")" == 2 ]] || fail "protoc refresh failure exceeded retry delay count"

# This retained runtime-image failure is a different narrow boundary: Gradle
# marks generateJooq failed because its jooqCodegen classpath is unresolved,
# before the JavaExec generator process can run.
write_runtime_jooq_captured_cause() {
  cat > "$CASE_DIR/runtime-jooq-cause.log" <<'LOG'
> Task :buildSrc:checkKotlinGradlePluginConfigurationErrors SKIPPED
> Task :buildSrc:compileKotlin FROM-CACHE
> Task :buildSrc:compileJava NO-SOURCE
> Task :buildSrc:compileGroovy NO-SOURCE
> Task :buildSrc:pluginDescriptors
> Task :buildSrc:processResources
> Task :buildSrc:classes
> Task :buildSrc:jar
> Task :account-service:writeJooqConfig
> Task :account-service:generateJooq FAILED

FAILURE: Build failed with an exception.

* What went wrong:
Execution failed for task ':account-service:generateJooq' (registered by plugin 'net.firedevops.firemud.jooq-conventions').
> Could not resolve all files for configuration ':account-service:jooqCodegen'.
   > Could not find org.jooq:jooq-meta-extensions:3.21.9.

      Searched in the following locations:
         - https://repo.maven.apache.org/maven2/org/jooq/jooq-meta-extensions/3.21.9/jooq-meta-extensions-3.21.9.pom

      Required by:
          project ':account-service'
   > Could not find org.postgresql:postgresql:42.7.14.
      Searched in the following locations:
         - https://repo.maven.apache.org/maven2/org/postgresql/postgresql/42.7.14/postgresql-42.7.14.pom
      Required by:
          project ':account-service'
   > Could not find org.jooq:jooq-meta:3.21.9.
      Searched in the following locations:
         - https://repo.maven.apache.org/maven2/org/jooq/jooq-meta/3.21.9/jooq-meta-3.21.9.pom
      Required by:
          project ':account-service' > org.jooq:jooq-codegen:3.21.9
> If the artifact you are trying to retrieve can be found in the repository but without metadata in 'Maven POM' format, you need to adjust the 'metadataSources { ... }' of the repository declaration.
* Try:
> Run with --stacktrace option to get the stack trace.
BUILD FAILED in 17s
LOG
}

compose_expected="--no-configuration-cache --max-workers=2 --parallel -Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8 -PincludeLoadTesting=false :account-service:bootJar :automation-scripting-service:bootJar :entity-management-service:bootJar :game-design-service:bootJar :game-logic-service:bootJar :game-session-service:bootJar :logging-admin-service:bootJar :social-groups-service:bootJar :spring-cloud-gateway:bootJar :tcp-proxy-service:bootJar :world-management-service:bootJar --info --console=plain"
new_case runtime-jooq-classpath-resolution
write_runtime_jooq_captured_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat "$CASE_DIR/runtime-jooq-cause.log"
  exit 1
fi
echo refreshed-runtime-jooq-resolution
exit 0'
run_compose_case 0
assert_call_count 2
assert_call 1 "$compose_expected"
assert_call 2 "--refresh-dependencies $compose_expected"
[[ "$(wc -l < "$CASE_DIR/locked-calls")" -eq 2 ]] || fail "runtime refresh did not retain locked execution"
[[ "$(sed -n '1p' "$CASE_DIR/locked-calls")" == "$compose_expected" ]] || fail "initial runtime task list changed before lock wrapper"
[[ "$(sed -n '2p' "$CASE_DIR/locked-calls")" == "--refresh-dependencies $compose_expected" ]] || fail "refreshed runtime task list changed before lock wrapper"
[[ "$(cat "$CASE_DIR/sleeps")" == 0 ]] || fail "missing runtime artifact added a transient-error delay"
assert_output_contains "Could not resolve all files for configuration ':account-service:jooqCodegen'."
assert_output_contains "refreshed-runtime-jooq-resolution"

# The exact resolution root is not enough when other generator, compile/test,
# or unknown failure work is present in the same complete command output.
new_case runtime-jooq-other-generator-progress
write_runtime_jooq_captured_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  echo "> Task :automation-scripting-service:generateJooq FROM-CACHE"
  cat "$CASE_DIR/runtime-jooq-cause.log"
  exit 1
fi
echo unexpected-retry
exit 0'
run_compose_case 1
assert_no_retry

new_case runtime-jooq-compile-progress
write_runtime_jooq_captured_cause
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  echo "> Task :account-service:compileJava"
  cat "$CASE_DIR/runtime-jooq-cause.log"
  exit 1
fi
echo unexpected-retry
exit 0'
run_compose_case 1
assert_no_retry

new_case runtime-jooq-mixed-cause
write_runtime_jooq_captured_cause
awk '/^\* Try:$/ { print "Could not create task :account-service:check because of unsupported plugin configuration." } { print }' \
  "$CASE_DIR/runtime-jooq-cause.log" > "$CASE_DIR/runtime-jooq-mixed-cause.log"
mv "$CASE_DIR/runtime-jooq-mixed-cause.log" "$CASE_DIR/runtime-jooq-cause.log"
# shellcheck disable=SC2016
write_wrapper 'cat "$CASE_DIR/runtime-jooq-cause.log"
exit 1'
run_compose_case 1
assert_no_retry

# A real generator failure is not a dependency failure and must retain its
# original result even though it came from the same JavaExec task.
new_case jooq-codegen-execution-failure
write_wrapper 'cat <<"LOG"
> Task :account-service:generateJooq FAILED
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task '\'':account-service:generateJooq'\''.
org.jooq.exception.DataAccessException: Invalid SQL migration syntax.
* Try:
> Run with --stacktrace option to get the stack trace.
BUILD FAILED in 2s
LOG
exit 1'
run_case account-service 1
assert_no_retry

# An additional cause in the exact captured shape makes it mixed and therefore
# ineligible, even though its repository-resolution portion would otherwise retry.
new_case captured-jooq-mixed-cause
write_jooq_captured_cause
awk '/^\* Try:$/ { print "Could not create task :account-service:check because of unsupported plugin configuration." } { print }' \
  "$CASE_DIR/jooq-cause.log" > "$CASE_DIR/jooq-mixed-cause.log"
mv "$CASE_DIR/jooq-mixed-cause.log" "$CASE_DIR/jooq-cause.log"
write_jooq_wrapper ''
run_case account-service 1
assert_no_retry

# Even the captured resolver/cache wrapper cannot retry after generator work or
# substantive module compilation has started.
new_case jooq-generator-already-started
write_jooq_captured_cause
write_jooq_wrapper '> Task :account-service:generateJooq FROM-CACHE'
run_case account-service 1
assert_no_retry

new_case jooq-compile-already-started
write_jooq_captured_cause
write_jooq_wrapper '> Task :account-service:compileJava'
run_case account-service 1
assert_no_retry

# The resolver retry is bounded and observes a logged numeric Retry-After.
new_case http-429
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat <<"LOG"
FAILURE: Build failed with an exception.
* What went wrong:
> Could not resolve all artifacts for configuration '\''classpath'\''.
> Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.10.
> Could not GET '\''https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.10/kotlin-gradle-plugin-api-2.4.10.pom'\''.
Received status code 429 from server: Too Many Requests
Retry-After: 5
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
  exit 1
fi
echo "refreshed-http-429-resolved"; exit 0'
run_case common-web-support 0
assert_call_count 2
[[ "$(cat "$CASE_DIR/sleeps")" == 5 ]] || fail "HTTP 429 did not observe Retry-After"

# Retain the PR 3220 buildSrc configuration failure, including the plugin
# repository disabling itself and a parent POM failing after a redirect.
write_buildsrc_429_cause() {
  cat > "$CASE_DIR/buildsrc-cause.log" <<'LOG'
FAILURE: Build failed with an exception.
* What went wrong:
A problem occurred configuring project ':buildSrc'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not resolve org.jetbrains.kotlin:kotlin-stdlib:2.4.10.
     Required by:
         buildscript of project ':buildSrc'
         buildscript of project ':buildSrc' > org.gradle.kotlin.kotlin-dsl:org.gradle.kotlin.kotlin-dsl.gradle.plugin:6.7.6 > org.gradle.kotlin:gradle-kotlin-dsl-plugins:6.7.6
      > Repository Gradle Central Plugin Repository is disabled due to earlier error below:
         > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.10.
            > Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.10/kotlin-gradle-plugin-api-2.4.10.pom'.
               > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.10/kotlin-gradle-plugin-api-2.4.10.pom'.
                  > Received status code 429 from server: Too Many Requests
   > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.10.
     Required by:
         buildscript of project ':buildSrc' > org.gradle.kotlin.kotlin-dsl:org.gradle.kotlin.kotlin-dsl.gradle.plugin:6.7.6 > org.gradle.kotlin:gradle-kotlin-dsl-plugins:6.7.6
      > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.10.
         > Could not parse POM https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin/2.4.10/kotlin-gradle-plugin-2.4.10.pom
            > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.4.10.
               > Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.4.10.
                  > Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugins-bom/2.4.10/kotlin-gradle-plugins-bom-2.4.10.pom'.
                     > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugins-bom/2.4.10/kotlin-gradle-plugins-bom-2.4.10.pom'.
                        > Received status code 429 from server: Too Many Requests
> There are 3 more failures with identical causes.
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 42s
LOG
}

write_buildsrc_wrapper() {
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat "$CASE_DIR/buildsrc-cause.log"
  exit 1
fi
echo buildsrc-refresh-result
if [[ "${BUILDSRC_REFRESH_EXIT:-0}" -eq 0 && -f "$CASE_DIR/emit-required-logging-proof.py" ]]; then
  python3 "$CASE_DIR/emit-required-logging-proof.py"
fi
exit "${BUILDSRC_REFRESH_EXIT:-0}"'
}

new_case captured-buildsrc-429
# Successful recovery still owes the real module runner's required current proof.
# Emit XML only inside the inert successful Gradle invocation, after stale XML invalidation.
cp "$ROOT_DIR/dev-tools/validation/inspect-test-results.sh" \
  "$CASE_DIR/dev-tools/validation/inspect-test-results.sh"
cat > "$CASE_DIR/emit-required-logging-proof.py" <<'PROOF'
import os
from pathlib import Path
import xml.etree.ElementTree as ET

suites = {
    "net.firedevops.firemud.loggingadmin.ModerationAccountUuidMigrationPostgresIntegrationTest": [
        "emptySchemaMigratesAndKeepsExactUuidWithoutChangingPolicyFields()",
        "populatedLegacyRowsBlockMigrationWithoutChangingRowsOrMigrationHistory()",
        "concurrentModerationWriterBlocksMigrationThenItsCommittedRowForcesRefusal()",
    ],
    "net.firedevops.firemud.loggingadmin.ReportAccountUuidMigrationPostgresIntegrationTest": [
        "freshSchemaMigratesWithCanonicalAccountUuidsAndNumericLocalIdentifiers()",
        "emptyAffectedTablesUpgradeFromV1007AndGenericLogAccountIdRemainsNumeric()",
        "existingCanonicalModerationRowsAreUntouchedByReportOnlyMigration()",
        "retainedPlayerReportRefusesWithoutChangingRowsOrMigrationHistory()",
        "migrationWaitsForConcurrentWriterAndRefusesAfterItsRowCommits()",
    ],
}
reports = Path(os.environ["CASE_DIR"]) / "services/logging-admin-service/build/test-results/integrationTest"
reports.mkdir(parents=True, exist_ok=True)
for index, (suite, cases) in enumerate(suites.items()):
    root = ET.Element("testsuite", name=suite, tests=str(len(cases)),
                      failures="0", errors="0", skipped="0")
    for case in cases:
        ET.SubElement(root, "testcase", classname=suite, name=case)
    ET.ElementTree(root).write(reports / f"TEST-{index}.xml")
PROOF
write_buildsrc_429_cause
write_buildsrc_wrapper
run_case logging-admin-service 0
assert_call_count 2
assert_call 1 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :logging-admin-service:check -PfullCheck --no-build-cache --no-configuration-cache :logging-admin-service:integrationTest --rerun --profile --info --console=plain"
assert_call 2 "--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :logging-admin-service:check -PfullCheck --no-build-cache --no-configuration-cache :logging-admin-service:integrationTest --rerun --profile --info --console=plain"
assert_rate_limit_delay
assert_output_contains "buildsrc-refresh-result"
assert_output_contains "Strict JUnit proof: passed"

# Auth, policy and conflict responses remain final, including mixed failures
# where the other dependency really did encounter a retryable HTTP 429.
for status in 401 403 409; do
  for status_scope in all mixed; do
    new_case "buildsrc-http-$status-$status_scope"
    write_buildsrc_429_cause
    if [[ "$status_scope" == all ]]; then
      sed -i "s/status code 429/status code $status/g" "$CASE_DIR/buildsrc-cause.log"
    else
      sed -i "0,/status code 429/s//status code $status/" "$CASE_DIR/buildsrc-cause.log"
    fi
    write_buildsrc_wrapper
    run_case logging-admin-service 1
    assert_no_retry
  done
done

for cause in 'Compilation failed' '> Access denied by repository policy' '> Unknown configuration failure'; do
  new_case "buildsrc-extra-${cause//[^[:alnum:]]/}"
  write_buildsrc_429_cause
  sed -i "/^[*] Try:/i $cause" "$CASE_DIR/buildsrc-cause.log"
  write_buildsrc_wrapper
  run_case logging-admin-service 1
  assert_no_retry
done

# Another project or configuration is still pure Maven Central throttling.
for boundary in project classpath; do
  new_case "buildsrc-generic-$boundary"
  write_buildsrc_429_cause
  case "$boundary" in
    project) sed -i 's/:buildSrc/:otherProject/g' "$CASE_DIR/buildsrc-cause.log" ;;
    classpath) sed -i 's/configuration '\''classpath'\''/configuration '\''runtimeClasspath'\''/' "$CASE_DIR/buildsrc-cause.log" ;;
  esac
  write_buildsrc_wrapper
  # This classifier-only fixture does not produce strict service JUnit proof.
  run_case common-web-support 0
  assert_call_count 2
  assert_rate_limit_delay
  assert_output_contains "Recognized Maven Central HTTP 429 throttling"
done

# Wrapper context cannot turn an unpinned dependency into an eligible retry.
new_case buildsrc-invalid-pin
write_buildsrc_429_cause
sed -i 's/:2.4.10\./:2.+./g' "$CASE_DIR/buildsrc-cause.log"
write_buildsrc_wrapper
run_case logging-admin-service 1
assert_no_retry

new_case buildsrc-refresh-failure
write_buildsrc_429_cause
write_buildsrc_wrapper
export BUILDSRC_REFRESH_EXIT=23
run_case logging-admin-service 23
unset BUILDSRC_REFRESH_EXIT
assert_call_count 2
assert_rate_limit_delay
assert_output_contains "Received status code 429"
assert_output_contains "buildsrc-refresh-result"

# All JARs must report matching coordinate and official resource/GET paths.
# These exact pre-execution failures retry with the original cache policy.
write_cold_jar_429_cause() {
  if [[ "$1" == buildsrc ]]; then
    cat > "$CASE_DIR/cause.log" <<'LOG'
FAILURE: Build failed with an exception.
* What went wrong:
A problem occurred configuring project ':buildSrc'.
> Could not resolve all artifacts for configuration 'classpath'.
   > Could not download kotlin-stdlib-2.4.21.jar (org.jetbrains.kotlin:kotlin-stdlib:2.4.21)
      > Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-stdlib/2.4.21/kotlin-stdlib-2.4.21.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.4.21/kotlin-stdlib-2.4.21.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download kotlin-gradle-plugin-api-2.4.21-gradle96.jar (org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.21)
      > Could not get resource 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.21/kotlin-gradle-plugin-api-2.4.21-gradle96.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.21/kotlin-gradle-plugin-api-2.4.21-gradle96.jar'.
            > Received status code 429 from server: Too Many Requests
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
  elif [[ "$1" == buf ]]; then
    cat > "$CASE_DIR/cause.log" <<'LOG'
> Task :buildSrc:compileKotlin FROM-CACHE
> Task :buildSrc:jar
1 problem was found storing the configuration cache.
- Task `:compileBufGeneratedJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultLegacyConfiguration'
FAILURE: Build failed with an exception.
* What went wrong:
Configuration cache state could not be cached: field `classpath` of task `:compileBufGeneratedJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultLegacyConfiguration'
> Could not resolve all files for configuration ':bufGeneratedJavaClasspath'.
   > Could not download grpc-protobuf-1.85.1.jar (io.grpc:grpc-protobuf:1.85.1)
      > Could not get resource 'https://repo.maven.apache.org/maven2/io/grpc/grpc-protobuf/1.85.1/grpc-protobuf-1.85.1.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/io/grpc/grpc-protobuf/1.85.1/grpc-protobuf-1.85.1.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download guava-33.6.0-jre.jar (com.google.guava:guava:33.6.0-android)
      > Could not get resource 'https://repo.maven.apache.org/maven2/com/google/guava/guava/33.6.0-jre/guava-33.6.0-jre.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/com/google/guava/guava/33.6.0-jre/guava-33.6.0-jre.jar'.
            > Received status code 429 from server: Too Many Requests
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
  else
    cat > "$CASE_DIR/cause.log" <<'LOG'
> Task :buildSrc:compileKotlin FROM-CACHE
> Task :buildSrc:jar
1 problem was found storing the configuration cache.
- Task `:recovery-controller-service:checkstyleIntegrationTest` of type `org.gradle.api.plugins.quality.Checkstyle`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultLegacyConfiguration'
FAILURE: Build failed with an exception.
* What went wrong:
Configuration cache state could not be cached: field `checkstyleClasspath` of task `:recovery-controller-service:checkstyleIntegrationTest` of type `org.gradle.api.plugins.quality.Checkstyle`: error writing value of type 'org.gradle.api.internal.artifacts.configurations.DefaultLegacyConfiguration'
> Could not resolve all files for configuration ':recovery-controller-service:checkstyle'.
   > Could not download checkstyle-14.4.0.jar (com.puppycrawl.tools:checkstyle:14.4.0)
      > Could not get resource 'https://repo.maven.apache.org/maven2/com/puppycrawl/tools/checkstyle/14.4.0/checkstyle-14.4.0.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/com/puppycrawl/tools/checkstyle/14.4.0/checkstyle-14.4.0.jar'.
            > Received status code 429 from server: Too Many Requests
   > Could not download xmlresolver-6.1.0-data.jar (org.xmlresolver:xmlresolver:6.1.0)
      > Could not get resource 'https://repo.maven.apache.org/maven2/org/xmlresolver/xmlresolver/6.1.0/xmlresolver-6.1.0-data.jar'.
         > Could not GET 'https://repo.maven.apache.org/maven2/org/xmlresolver/xmlresolver/6.1.0/xmlresolver-6.1.0-data.jar'.
            > Received status code 429 from server: Too Many Requests
* Try:
> Run with --stacktrace option to get the stack trace.
LOG
  fi
}

for scope in buildsrc buf checkstyle; do
  module=common-web-support
  checkstyle_scenarios=()
  if [[ "$scope" == checkstyle ]]; then
    module=recovery-controller-service
    checkstyle_scenarios=(recovered-test-fixtures wrong-field wrong-type wrong-classifier wrong-classifier-coordinate checkstyle-started jooq-jvm-crash)
  fi
  original_command="--max-workers=2 -Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8 :$module:check -PfullCheck --profile --info --console=plain"
  if [[ "$scope" == buf ]]; then
    module=:compileBufGeneratedJava
    original_command=compileBufGeneratedJava
  fi

  for scenario in recovered repeated invalid-owner invalid-configuration extra-configuration wrong-resource wrong-get wrong-jar incomplete-chain mixed-status mixed-cause compile-started test-started "${checkstyle_scenarios[@]}"; do
    new_case "cold-jars-$scope-$scenario"
    write_cold_jar_429_cause "$scope"
    expected_status=1
    case "$scenario" in
      recovered) expected_status=0 ;;
      recovered-test-fixtures)
        sed -i 's/:checkstyleIntegrationTest/:checkstyleTestFixtures/g' "$CASE_DIR/cause.log"
        expected_status=0
        ;;
      repeated) ;;
      invalid-owner)
        sed -i 's/project '\'':buildSrc'\''/project '\'':otherProject'\''/; s/:compileBufGeneratedJava/:other:compileBufGeneratedJava/g; s/:recovery-controller-service:checkstyleIntegrationTest/:other:checkstyleIntegrationTest/g' "$CASE_DIR/cause.log"
        ;;
      invalid-configuration) sed -i "s/configuration 'classpath'/configuration 'runtimeClasspath'/; s/:bufGeneratedJavaClasspath/:compileClasspath/; s/:recovery-controller-service:checkstyle'/:recovery-controller-service:compileClasspath'/" "$CASE_DIR/cause.log" ;;
      extra-configuration) sed -i "/^[*] Try:/i > Could not resolve all files for configuration ':unrelated'." "$CASE_DIR/cause.log" ;;
      wrong-resource) sed -i '/Could not get resource/s,https://[^/]*/,https://repository.invalid/,' "$CASE_DIR/cause.log" ;;
      wrong-get) sed -i '/Could not GET/s/repo.maven.apache.org/plugins.gradle.org/' "$CASE_DIR/cause.log" ;;
      wrong-jar) sed -i '/Could not GET/s/\.jar/\.sources.jar/' "$CASE_DIR/cause.log" ;;
      incomplete-chain) sed -i '/Could not GET/d' "$CASE_DIR/cause.log" ;;
      mixed-status) sed -i '0,/429 from server: Too Many Requests/s//403 from server: Forbidden/' "$CASE_DIR/cause.log" ;;
      mixed-cause) sed -i '/^[*] Try:/i > Dependency verification failed' "$CASE_DIR/cause.log" ;;
      compile-started) sed -i '1i > Task :compileBufGeneratedJava FAILED' "$CASE_DIR/cause.log" ;;
      test-started) sed -i '1i > Task :logging-admin-service:test' "$CASE_DIR/cause.log" ;;
      wrong-field) sed -i 's/checkstyleClasspath/source/' "$CASE_DIR/cause.log" ;;
      wrong-type) sed -i 's/org\.gradle\.api\.plugins\.quality\.Checkstyle/example.Checkstyle/' "$CASE_DIR/cause.log" ;;
      wrong-classifier) sed -i 's/xmlresolver-6\.1\.0-data\.jar/xmlresolver-6.1.0-sources.jar/g' "$CASE_DIR/cause.log" ;;
      wrong-classifier-coordinate) sed -i 's/org\.xmlresolver:/example:/g; s,/org/xmlresolver/xmlresolver/,/example/xmlresolver/,g' "$CASE_DIR/cause.log" ;;
      checkstyle-started) sed -i '1i > Task :recovery-controller-service:checkstyleMain FAILED' "$CASE_DIR/cause.log" ;;
      jooq-jvm-crash) sed -i '1i # A fatal error has been detected by the Java Runtime Environment:\n# SIGSEGV (0xb)' "$CASE_DIR/cause.log" ;;
    esac
    # shellcheck disable=SC2016
    write_wrapper 'if [[ "$call_count" -eq 1 || "$FIXTURE_RETRY_EXIT" -ne 0 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi; exit 0'
    FIXTURE_RETRY_EXIT="$expected_status" run_case "$module" "$expected_status"
    if [[ "$scenario" == recovered || "$scenario" == recovered-test-fixtures ]]; then
      assert_call_count 2
      assert_call 1 "$original_command"
      assert_call 2 "$original_command"
      assert_rate_limit_delay
      assert_output_contains "with cached dependency metadata"
    elif [[ "$scenario" == repeated ]]; then
      assert_call 1 "$original_command"
      assert_generic_429_retries
    else
      assert_no_retry
    fi
  done
done

# An explicit caller refresh flag remains effective on both attempts.
for refresh_flag in --refresh-dependencies -U; do
  new_case "explicit-buf-refresh-${refresh_flag#-}"
  write_cold_jar_429_cause buf
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 ]]; then cat "$CASE_DIR/cause.log"; exit 1; fi'
  run_case :compileBufGeneratedJava 0 "$refresh_flag"
  assert_call_count 2
  assert_call 1 "compileBufGeneratedJava $refresh_flag"
  assert_call 2 "compileBufGeneratedJava $refresh_flag"
  assert_output_contains "with the caller-requested dependency metadata refresh"
done

# A Retry-After beyond the short retry budget fails closed without waiting.
new_case long-retry-after
write_wrapper 'cat <<"LOG"
FAILURE: Build failed with an exception.
* What went wrong:
> Could not resolve all artifacts for configuration '\''classpath'\''.
> Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.10.
> Could not GET '\''https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.10/kotlin-gradle-plugin-api-2.4.10.pom'\''.
Received status code 429 from server: Too Many Requests
Retry-After: 60
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

# Bounded numeric Retry-After parsing canonicalizes base-ten input before any
# arithmetic, accepts 08, and refuses values outside the configured window.
run_retry_after_case() {
  local case_name="$1"
  local retry_after="$2"
  local expected_status="$3"
  local expected_delay="$4"

  new_case "$case_name"
  write_wrapper "if [[ \"\$call_count\" -eq 1 ]]; then
cat <<'LOG'
FAILURE: Build failed with an exception.
* What went wrong:
> Could not resolve all artifacts for configuration 'classpath'.
> Could not resolve org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.10.
> Could not GET 'https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-gradle-plugin-api/2.4.10/kotlin-gradle-plugin-api-2.4.10.pom'.
Received status code 429 from server: Too Many Requests
Retry-After: $retry_after
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1
fi
echo retried-after-retry-after; exit 0"
  run_case common-web-support "$expected_status"
  if [[ "$expected_status" -eq 0 ]]; then
    assert_call_count 2
    [[ "$(cat "$CASE_DIR/sleeps")" == "$expected_delay" ]] || fail "$case_name used the wrong bounded delay"
  else
    assert_no_retry
  fi
}

run_retry_after_case leading-zero-08 08 0 8
run_retry_after_case retry-after-30 30 0 30
run_retry_after_case retry-after-31 31 1 ''
run_retry_after_case retry-after-huge 18446744073709551616 1 ''
run_retry_after_case retry-after-unbounded 00000000000000000000000000000000000000000000000000000000 1 ''
run_retry_after_case retry-after-malformed 1e3 1 ''
run_retry_after_case retry-after-date 'Wed, 21 Oct 2015 07:28:00 GMT' 1 ''

# Real test execution and compiler diagnostics must retain the first failure.
new_case executed-test
write_wrapper 'cat <<"LOG"
> Task :common-web-support:test
FAILURE: Build failed with an exception.
* What went wrong:
> Could not resolve all files for configuration '\''runtimeClasspath'\''.
> Could not find org.example:missing-lib:1.2.3.
  Searched in the following locations:
    - https://repo.maven.apache.org/maven2/org/example/missing-lib/1.2.3/missing-lib-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

new_case compiler-failure
write_wrapper 'cat <<"LOG"
> Task :common-web-support:compileJava FAILED
error: cannot find symbol
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task '\'':common-web-support:compileJava'\''.
Could not resolve all files for configuration '\''compileClasspath'\''.
Could not find org.example:missing-lib:1.2.3.
Searched in the following locations:
  - https://repo.maven.apache.org/maven2/org/example/missing-lib/1.2.3/missing-lib-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry
assert_diagnostic_count 1
[[ "$(cat "$CASE_DIR/diagnostic-calls")" == *":common-web-support:firemudCompileFailureFacts" ]] || \
  fail "compiler facts task was not invoked in the failed module project"

# A genuine test failure remains a failure even when a dependency-shaped
# message appears later in the retained output.
new_case test-failure
write_wrapper 'cat <<"LOG"
> Task :common-web-support:test FAILED
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task '\'':common-web-support:test'\''.
There were failing tests.
> Could not resolve all files for configuration '\''runtimeClasspath'\''.
> Could not find org.example:missing-lib:1.2.3.
Searched in the following locations:
  - https://repo.maven.apache.org/maven2/org/example/missing-lib/1.2.3/missing-lib-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

# Unrelated configuration errors and interrupted Gradle processes do not retry.
new_case unrelated-configuration
write_wrapper 'printf "%s\\n" "FAILURE: Build failed with an exception." "* What went wrong:" "Could not create task :common-web-support:check." "* Try:" "BUILD FAILED"; exit 1'
run_case common-web-support 1
assert_no_retry

# A dependency-shaped diagnostic outside the final Gradle cause cannot trigger
# refresh when the actual fatal body is an unrelated configuration failure.
new_case dependency-text-outside-failure
# shellcheck disable=SC2016
write_wrapper 'cat <<"LOG"
> Could not resolve all artifacts for configuration '\''classpath'\''.
> Could not find org.example:old-missing:1.2.3.
Searched in the following locations:
https://repo.maven.apache.org/maven2/org/example/old-missing/1.2.3/old-missing-1.2.3.pom
FAILURE: Build failed with an exception.
* What went wrong:
Could not create task :common-web-support:check because of an unsupported plugin configuration.
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

# A second unrelated cache/configuration cause invalidates an otherwise
# dependency-shaped body.
new_case mixed-resolution-and-cache-failure
# shellcheck disable=SC2016
write_wrapper 'cat <<"LOG"
FAILURE: Build failed with an exception.
* What went wrong:
1 problem was found storing the configuration cache.
Configuration cache state could not be cached: field `classpath` of task `:common-data-runtime:compileJava` of type `org.gradle.api.tasks.compile.JavaCompile`: error writing value of type '\''org.gradle.api.internal.artifacts.configurations.DefaultResolvableConfiguration'\''
> Could not resolve all files for configuration :common-data-runtime:compileClasspath.
> Could not find spring-boot-starter-jdbc-4.1.1.jar (org.springframework.boot:spring-boot-starter-jdbc:4.1.1).
  Searched in the following locations:
    - https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-jdbc/4.1.1/spring-boot-starter-jdbc-4.1.1.jar
Could not cache task `:other:processResources` due unsupported configuration value.
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

# A canceled process never enters the dependency classifier or retries.
new_case interrupted
write_wrapper 'cat <<"LOG"
FAILURE: Build failed with an exception.
* What went wrong:
> Build was cancelled by user.
> Could not resolve all artifacts for configuration '\''classpath'\''.
> Could not find org.jetbrains.kotlin:kotlin-stdlib:2.4.10.
Searched in the following locations:
  - https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-stdlib/2.4.10/kotlin-stdlib-2.4.10.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED
LOG
exit 130'
run_case common-web-support 130
assert_no_retry

# A compile task that failed while resolving its input classpath may retry;
# compiler diagnostics with dependency-shaped text remain a final failure.
new_case compile-input-resolution
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
cat <<"LOG"
> Task :common-web-support:compileJava FAILED
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task '\'':common-web-support:compileJava'\''.
> Could not resolve all files for configuration '\'':common-web-support:compileClasspath'\''.
> Could not find org.example:missing-lib:1.2.3.
  Searched in the following locations:
    - https://repo.maven.apache.org/maven2/org/example/missing-lib/1.2.3/missing-lib-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1
fi
echo refreshed-compile-classpath; exit 0'
run_case common-web-support 0
assert_call_count 2
assert_output_contains "Execution failed for task ':common-web-support:compileJava'."

# Compile test source tasks are compile inputs, not test execution tasks; both
# source sets may retry only when their matching compile classpath is unresolved.
run_compile_input_case() {
  local case_name="$1"
  local task_name="$2"
  local configuration="$3"

  new_case "$case_name"
  # shellcheck disable=SC2016
  write_wrapper "if [[ \"\$call_count\" -eq 1 ]]; then
cat <<'LOG'
> Task :common-web-support:${task_name} FAILED
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task ':common-web-support:${task_name}'.
> Could not resolve all files for configuration ':common-web-support:${configuration}'.
> Could not find org.example:test-fixture:1.2.3.
  Searched in the following locations:
    https://repo.maven.apache.org/maven2/org/example/test-fixture/1.2.3/test-fixture-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1
fi
echo compile-input-refreshed; exit 0"
  run_case common-web-support 0
  assert_call_count 2
  assert_output_contains "Execution failed for task ':common-web-support:${task_name}'."
}

run_compile_input_case test-source-input-resolution compileTestJava testCompileClasspath
run_compile_input_case integration-test-source-input-resolution compileIntegrationTestJava integrationTestCompileClasspath
run_compile_input_case cross-service-source-input-resolution compileCrossServiceTestJava crossServiceTestCompileClasspath

# A compiler diagnostic from test-source compilation and a completed compile
# task both remain final failures, even with dependency-shaped output present.
new_case test-source-compiler-failure
write_wrapper 'cat <<"LOG"
> Task :common-web-support:compileTestJava FAILED
error: cannot find symbol
FAILURE: Build failed with an exception.
* What went wrong:
Execution failed for task '\'':common-web-support:compileTestJava'\''.
> Could not resolve all files for configuration '\'':common-web-support:testCompileClasspath'\''.
> Could not find org.example:test-fixture:1.2.3.
  Searched in the following locations:
    https://repo.maven.apache.org/maven2/org/example/test-fixture/1.2.3/test-fixture-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

new_case completed-test-source-compile
write_wrapper 'cat <<"LOG"
> Task :common-web-support:compileTestJava
FAILURE: Build failed with an exception.
* What went wrong:
> Could not resolve all files for configuration '\'':common-web-support:testCompileClasspath'\''.
> Could not find org.example:test-fixture:1.2.3.
  Searched in the following locations:
    https://repo.maven.apache.org/maven2/org/example/test-fixture/1.2.3/test-fixture-1.2.3.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED in 1s
LOG
exit 1'
run_case common-web-support 1
assert_no_retry

# Retry failure is the final check result; the first attempt remains in output.
new_case second-attempt-failure
# shellcheck disable=SC2016
write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat <<"LOG"
FAILURE: Build failed with an exception.
* What went wrong:
> Could not resolve all artifacts for configuration '\''classpath'\''.
> Could not find org.jetbrains.kotlin:kotlin-stdlib:2.4.10.
Searched in the following locations:
  - https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-stdlib/2.4.10/kotlin-stdlib-2.4.10.pom
* Try:
> Run with --stacktrace option for details.
BUILD FAILED
LOG
  exit 1
fi
echo "refresh-attempt-still-failed"; exit 23'
run_case common-web-support 23
assert_call_count 2
assert_output_contains "Could not find org.jetbrains.kotlin:kotlin-stdlib:2.4.10."
assert_output_contains "refresh-attempt-still-failed"

# Invalid module text is rejected before invoking the Gradle wrapper.
new_case invalid-module
write_wrapper 'exit 0'
run_case '../common-web-support' 64
assert_call_count 0

# A failed output tee invalidates classification; do not attempt a refresh.
new_case log-capture-failure
write_wrapper 'printf "%s\\n" "FAILURE: Build failed with an exception." "* What went wrong:" "Could not resolve all artifacts for configuration classpath." "Could not find org.jetbrains.kotlin:kotlin-stdlib:2.4.10." "Searched in the following locations:" "https://plugins.gradle.org/m2/org/jetbrains/kotlin/kotlin-stdlib/2.4.10/kotlin-stdlib-2.4.10.pom" "BUILD FAILED"; exit 1'
cat > "$CASE_DIR/bin/tee" <<'TEE'
#!/usr/bin/env bash
cat
exit 1
TEE
chmod +x "$CASE_DIR/bin/tee"
run_case common-web-support 125
assert_no_retry

prepare_jacoco_case() {
  new_case "$1"
  mkdir -p "$CASE_DIR/dev-tools/tests"
  cp "$ROOT_DIR/dev-tools/tests/jacoco-combined-report-contract.sh" "$CASE_DIR/dev-tools/tests/"
}

# shellcheck disable=SC2030,SC2031
run_jacoco_case() (
  cd "$CASE_DIR"
  export CASE_DIR
  export FAKE_CALL_LOG="$CASE_DIR/calls"
  export FAKE_DIAGNOSTIC_CALL_LOG="$CASE_DIR/diagnostic-calls"
  export FAKE_LOCK_CALL_LOG="$CASE_DIR/locked-calls"
  export FAKE_SLEEP_LOG="$CASE_DIR/sleeps"
  export PATH="$CASE_DIR/bin:$PATH"
  bash ./dev-tools/tests/jacoco-combined-report-contract.sh > "$CASE_DIR/output" 2>&1
)

# An eligible first graph gets one cached-metadata retry. The real script then checks
# all six graphs, including failures in the graph content itself.
for report_result in valid invalid; do
  prepare_jacoco_case "jacoco-task-graph-recovered-$report_result"
  write_buildsrc_429_cause
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 ]]; then
  cat "$CASE_DIR/buildsrc-cause.log"
  exit 1
fi
if [[ "${1:-}" == --refresh-dependencies ]]; then shift; fi
case "$1" in
  :common-saga:test) echo ":common-saga:test SKIPPED" ;;
  :common-saga:check|:common-saga:jacocoTestReport)
    printf "%s\n" ":common-saga:integrationTest SKIPPED" ":common-saga:jacocoTestReport SKIPPED" ;;
  :account-service:jacocoTestReport|:game-session-service:jacocoTestReport)
    echo "$1 SKIPPED" ;;
  :world-management-service:jacocoTestReport)
    if [[ "${FAKE_JACOCO_REPORT_RESULT:?}" == invalid ]]; then
      echo ":world-management-service:classes SKIPPED"
    fi
    echo "$1 SKIPPED" ;;
  *) exit 99 ;;
esac'
  status=0
  FAKE_JACOCO_REPORT_RESULT="$report_result" run_jacoco_case || status=$?
  if [[ "$report_result" == valid ]]; then
    [[ "$status" -eq 0 ]] || fail "JaCoCo graph did not recover from eligible bootstrapping failure"
    assert_output_contains "JaCoCo combined and slow-service partition report task graph contracts passed"
  else
    [[ "$status" -eq 1 ]] || fail "JaCoCo accepted a malformed graph after recovery"
    assert_output_contains "World coverage aggregation recompiled classes instead of using measured partition classes."
  fi
  assert_call_count 7
  assert_call 1 ":common-saga:test -PfullCheck --dry-run --no-configuration-cache"
  assert_call 2 ":common-saga:test -PfullCheck --dry-run --no-configuration-cache"
  assert_call 3 ":common-saga:check -PfullCheck --dry-run --no-configuration-cache"
  assert_call 4 ":common-saga:jacocoTestReport -PfullCheck --dry-run --no-configuration-cache"
  aggregate_call=5
  for aggregate in account-service game-session-service world-management-service; do
    assert_call "$aggregate_call" ":$aggregate:jacocoTestReport -PfullCheck -PslowServiceCiCoverageAggregate=$aggregate -PslowServiceCiCoverageClassesDirectory=build/slow-service-ci-verified-classes --dry-run --configuration-cache --configuration-cache-problems=fail"
    aggregate_call=$((aggregate_call + 1))
  done
  ! grep -q '^--refresh-dependencies ' "$CASE_DIR/calls" || fail "JaCoCo refreshed dependencies for Maven Central throttling"
  assert_rate_limit_delay
  cmp "$CASE_DIR/calls" "$CASE_DIR/locked-calls" || fail "JaCoCo bypassed the existing locked runner"
done

# Preserve unrelated Gradle configuration failures without another attempt.
prepare_jacoco_case jacoco-task-graph-semantic-failure
write_wrapper 'printf "%s\n" "FAILURE: Build failed with an exception." "* What went wrong:" "Could not create task :common-saga:test." "* Try:" "BUILD FAILED"; exit 42'
status=0
run_jacoco_case || status=$?
[[ "$status" -eq 42 ]] || fail "JaCoCo task-graph semantic failure did not retain exit code 42"
assert_no_retry
assert_output_contains "Could not create task :common-saga:test."
cmp "$CASE_DIR/calls" "$CASE_DIR/locked-calls" || fail "JaCoCo bypassed the existing locked runner"

echo "Gradle dependency-recovery contract passed."


# The normal module path retries the unchanged invocation once after a verified
# archive recovery. A second wrapper failure remains failed and is not retried.
for retry_result in success failure; do
  new_case "distribution-$retry_result"
  mkdir -p "$CASE_DIR/gradle/wrapper"
  fixture_sha="$(printf '%s' 'controlled pinned distribution archive' | sha256sum | cut -d ' ' -f 1)"
  printf '%s\n' 'distributionBase=GRADLE_USER_HOME' 'distributionPath=wrapper/dists' \
    'zipStoreBase=GRADLE_USER_HOME' 'zipStorePath=wrapper/dists' \
    'distributionUrl=https\://services.gradle.org/distributions/gradle-9.9.0-bin.zip' \
    "distributionSha256Sum=$fixture_sha" > "$CASE_DIR/gradle/wrapper/gradle-wrapper.properties"
  cat > "$CASE_DIR/bin/curl" <<'CURL_DISTRIBUTION'
#!/usr/bin/env python3
import hashlib
import json
from pathlib import Path
import sys
payload = b"controlled pinned distribution archive"
output = Path(sys.argv[sys.argv.index("-o") + 1])
if sys.argv[-1].endswith("/releases/tags/v9.9.0"):
    output.write_text(json.dumps({"tag_name": "v9.9.0", "assets": [{"id": 7, "name": "gradle-9.9.0-bin.zip", "size": len(payload), "digest": "sha256:" + hashlib.sha256(payload).hexdigest()}]}))
else:
    assert sys.argv[-1] == "https://api.github.com/repos/gradle/gradle-distributions/releases/assets/7"
    output.write_bytes(payload)
CURL_DISTRIBUTION
  chmod +x "$CASE_DIR/bin/curl"
  # shellcheck disable=SC2016
  write_wrapper 'if [[ "$call_count" -eq 1 || "${FAKE_DISTRIBUTION_RETRY_RESULT:-}" == failure ]]; then
    echo "Downloading https://services.gradle.org/distributions/gradle-9.9.0-bin.zip"
    echo "java.io.IOException: Server returned HTTP response code: 504 for URL: https://services.gradle.org/distributions/gradle-9.9.0-bin.zip"
    exit 1
  fi
  exit 0'
  expected=0
  [[ "$retry_result" == success ]] || expected=1
  GRADLE_USER_HOME="$CASE_DIR/gradle-cache" FAKE_DISTRIBUTION_RETRY_RESULT="$retry_result" run_case common-web-support "$expected"
  assert_call_count 2
  [[ "$(sed -n '1p' "$CASE_DIR/calls")" == "$(sed -n '2p' "$CASE_DIR/calls")" ]] || fail "distribution recovery changed the Gradle invocation"
  ! grep -Fq -- '--refresh-dependencies' "$CASE_DIR/calls" || fail "distribution transport must not force dependency refresh"
  assert_output_contains "Recovered the pinned wrapper distribution before task execution"
done

# Exercise the wrapper transport recovery separately from Maven metadata refresh.
python3 - "$RECOVERY_RUNNER" <<'PY_DISTRIBUTION_TEST'
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

runner = Path(sys.argv[1]).read_text()
code = runner.split("<<'PY_DISTRIBUTION'\n", 1)[1].split("\nPY_DISTRIBUTION\n", 1)[0]
url = "https://services.gradle.org/distributions/gradle-9.9.0-bin.zip"
payload = b"controlled pinned distribution archive"
checksum = hashlib.sha256(payload).hexdigest()

class DistributionRecovery(unittest.TestCase):
    def attempt(self, *, log=None, changes=None, metadata=None, body=payload, args=(), error=None, existing=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            props = {
                "distributionBase": "GRADLE_USER_HOME", "distributionPath": "wrapper/dists",
                "zipStoreBase": "GRADLE_USER_HOME", "zipStorePath": "wrapper/dists",
                "distributionUrl": url.replace(":", "\\:"), "distributionSha256Sum": checksum,
            }
            props.update(changes or {})
            properties = root / "gradle/wrapper/gradle-wrapper.properties"
            properties.parent.mkdir(parents=True)
            properties.write_text("".join(f"{key}={value}\n" for key, value in props.items() if value is not None))
            log_path = root / "normal.log"
            log_path.write_text(log if log is not None else f'Downloading {url}\nException in thread "main" java.io.IOException: Server returned HTTP response code: 504 for URL: {url}\n')
            release = metadata if metadata is not None else {"tag_name": "v9.9.0", "assets": [{"id": 7, "name": "gradle-9.9.0-bin.zip", "size": len(payload), "digest": f"sha256:{checksum}"}]}
            cache = root / "cache"
            number = int.from_bytes(hashlib.md5(url.encode()).digest(), "big")
            key = ""
            while number:
                number, remainder = divmod(number, 36)
                key = "0123456789abcdefghijklmnopqrstuvwxyz"[remainder] + key
            target = cache / "wrapper/dists/gradle-9.9.0-bin" / key / "gradle-9.9.0-bin.zip"
            if existing is not None:
                target.parent.mkdir(parents=True)
                target.write_bytes(existing)
            calls = []
            def fetch(command, **options):
                calls.append(command)
                self.assertEqual(command[0], "curl")
                self.assertTrue(options["check"])
                self.assertLessEqual(options["timeout"], 80)
                if error is not None:
                    raise error
                output = Path(command[command.index("-o") + 1])
                if command[-1].endswith("/releases/tags/v9.9.0"):
                    self.assertIn("Accept: application/vnd.github+json", command)
                    output.write_text(json.dumps(release))
                else:
                    self.assertEqual(command[-1], "https://api.github.com/repos/gradle/gradle-distributions/releases/assets/7")
                    self.assertIn("Accept: application/octet-stream", command)
                    output.write_bytes(body)
                return subprocess.CompletedProcess(command, 0)
            with patch.object(sys, "argv", ["recovery", str(root), str(log_path), *args]), patch.dict(os.environ, {"GRADLE_USER_HOME": str(cache)}), patch("subprocess.run", side_effect=fetch), contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as outcome:
                    exec(compile(code, "distribution-recovery", "exec"), {})
            return outcome.exception.code, calls, target.read_bytes() if target.exists() else None

    def test_exact_pinned_distribution_uses_official_api_and_keeps_bytes(self):
        status, calls, stored = self.attempt()
        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        self.assertEqual(stored, payload)

    def test_existing_verified_archive_is_not_replaced(self):
        status, calls, stored = self.attempt(existing=payload)
        self.assertEqual((status, calls, stored), (0, [], payload))
        status, calls, stored = self.attempt(existing=b"unexpected existing archive")
        self.assertEqual((status, calls, stored), (1, [], b"unexpected existing archive"))

    def test_task_test_compile_and_unrecognized_failures_never_fetch(self):
        base = f'Downloading {url}\nException in thread "main" java.io.IOException: Server returned HTTP response code: 504 for URL: {url}\n'
        for log in ["unrelated failure", base.replace("504", "404"), base.replace(url, url.replace("9.9.0", "9.8.2")), "> Task :account-service:test\n" + base, "\x1b[31m> Task :account-service:test\x1b[0m\n" + base, "Compilation failed\n" + base, "There were failing tests\n" + base, "BUILD FAILED\n" + base, "java.lang.IllegalStateException: unrelated failure\n" + base, base + "Downloading https://untrusted.example/other.zip\n"]:
            with self.subTest(log=log):
                status, calls, stored = self.attempt(log=log)
                self.assertEqual((status, calls, stored), (1, [], None))

    def test_bad_pin_layout_and_different_cache_args_never_fetch(self):
        for changes in [{"distributionSha256Sum": None}, {"distributionSha256Sum": "bad"}, {"distributionUrl": "https://untrusted.example/gradle-9.9.0-bin.zip"}, {"zipStorePath": "other"}, {"distributionBase": "PROJECT"}]:
            with self.subTest(changes=changes):
                self.assertEqual(self.attempt(changes=changes)[:2], (1, []))
        for args in [("-g", "/other"), ("--gradle-user-home=/other",)]:
            self.assertEqual(self.attempt(args=args)[:2], (1, []))

    def test_malformed_or_mismatched_release_metadata_does_not_download_asset(self):
        base = {"tag_name": "v9.9.0", "assets": [{"id": 7, "name": "gradle-9.9.0-bin.zip", "size": len(payload), "digest": f"sha256:{checksum}"}]}
        variants = [{}, [], {**base, "assets": None}, {**base, "assets": ["malformed"]}, {**base, "tag_name": "v9.8.2"}, {**base, "draft": True}, {**base, "prerelease": True}, {**base, "assets": []}, {**base, "assets": base["assets"] * 2}]
        for change in [{"id": True}, {"id": 0}, {"size": 0}, {"size": 536870913}, {"digest": "sha256:" + "0" * 64}]:
            variants.append({**base, "assets": [{**base["assets"][0], **change}]})
        for metadata in variants:
            with self.subTest(metadata=metadata):
                status, calls, stored = self.attempt(metadata=metadata)
                self.assertEqual(status, 1)
                self.assertEqual(len(calls), 1)
                self.assertIsNone(stored)

    def test_download_error_and_checksum_or_size_mismatch_publish_nothing(self):
        for body in [payload + b"extra", b"x" * len(payload)]:
            status, calls, stored = self.attempt(body=body)
            self.assertEqual((status, len(calls), stored), (1, 2, None))
        status, calls, stored = self.attempt(error=subprocess.CalledProcessError(22, "curl"))
        self.assertEqual((status, len(calls), stored), (1, 1, None))

unittest.main(argv=["distribution-recovery"], exit=True)
PY_DISTRIBUTION_TEST
GRADLE_COMMAND_PATTERN='^[[:space:]]*(-[[:space:]]+)?(run:[[:space:]]+)?\./gradlew([[:space:]]|$)'
for command_form in '- run: ./gradlew :check' './gradlew'; do
  printf '%s\n' "$command_form" | grep -Eq "$GRADLE_COMMAND_PATTERN" || fail "Gradle wrapper command form was not detected: $command_form"
done

for workflow in "$ROOT_DIR/.github/workflows/ci.yml" "$ROOT_DIR/.github/workflows/runtime-images.yml" \
  "$ROOT_DIR/.github/actions/check-gradle-module/action.yml" \
  "$ROOT_DIR/.github/actions/aggregate-slow-service-coverage/action.yml"; do
  [[ -f "$workflow" ]] || fail "Missing Gradle bootstrap owner: $workflow"
  if grep -Eq "$GRADLE_COMMAND_PATTERN" "$workflow"; then
    fail "Gradle bootstrap bypasses bounded distribution recovery in $workflow"
  fi
done
echo "Official Gradle distribution transport contracts passed"
