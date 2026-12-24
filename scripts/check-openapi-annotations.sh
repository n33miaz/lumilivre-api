#!/usr/bin/env bash
# Lists every OpenAPI documentation gap before failing, so one run is enough to
# fix them all. The Swagger bundles ship in pt_BR and en_US only.
set -euo pipefail

CONTROLLER_DIR="src/main/java/br/com/lumilivre/api/controller"
SWAGGER_I18N_DIR="src/main/resources/i18n/swagger"
GAPS=0

report() {
  echo "ERROR: $1"
  GAPS=$((GAPS + 1))
}

mapping_count=$(grep -RhoE '@(Get|Post|Put|Delete|Patch)Mapping' "$CONTROLLER_DIR" | wc -l | tr -d ' ')
operation_count=$(grep -Rho '@Operation(' "$CONTROLLER_DIR" | wc -l | tr -d ' ')
tag_count=$(grep -Rho '@Tag(' "$CONTROLLER_DIR" | wc -l | tr -d ' ')
controller_count=$(find "$CONTROLLER_DIR" -name '*Controller.java' | wc -l | tr -d ' ')

if [ "$mapping_count" != "$operation_count" ]; then
  report "OpenAPI operation coverage mismatch: mappings=$mapping_count operations=$operation_count"
fi

if [ "$tag_count" != "$controller_count" ]; then
  report "OpenAPI tag coverage mismatch: controllers=$controller_count tags=$tag_count"
fi

missing_operation_ids=$(grep -Rho '@Operation([^)]*)' "$CONTROLLER_DIR" | grep -vc 'operationId = ' || true)
if [ "$missing_operation_ids" != "0" ]; then
  report "Found $missing_operation_ids @Operation annotations without operationId."
fi

operation_ids=$(grep -RhoE '@Operation\(operationId = "[^"]+"' "$CONTROLLER_DIR" | sed -E 's/.*operationId = "([^"]+)".*/\1/' | LC_ALL=C sort -u)

for locale in pt_BR en_US; do
  expected=$(printf '%s\n' "$operation_ids" | sed -E 's/.*/swagger.operation.&.summary\nswagger.operation.&.description/' | LC_ALL=C sort)
  defined=$(find "$SWAGGER_I18N_DIR" -name "*_${locale}.properties" -exec sed -nE 's/^[[:space:]]*(swagger\.operation\.[A-Za-z0-9_.-]+)[[:space:]]*=.*/\1/p' {} + | LC_ALL=C sort -u)

  if ! missing=$(LC_ALL=C comm -23 <(printf '%s\n' "$expected") <(printf '%s\n' "$defined")); then
    echo "ERROR: could not compare the $locale swagger bundles with the controllers."
    exit 1
  fi

  while IFS= read -r key; do
    [ -n "$key" ] || continue
    operation_id="${key#swagger.operation.}"
    report "Missing ${key##*.} key for operation '${operation_id%.*}' in $locale swagger bundles."
  done <<< "$missing"
done

if [ "$GAPS" -ne 0 ]; then
  echo "OpenAPI annotation coverage check failed: $GAPS gap(s)."
  exit 1
fi

echo "OpenAPI annotation coverage check passed."
