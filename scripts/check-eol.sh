#!/usr/bin/env bash
set -euo pipefail

# Text files are LF by policy except Windows command scripts, which are CRLF.
mixed=0
while IFS= read -r -d '' file; do
  if [[ "$file" == *.bat || "$file" == *.cmd ]]; then
    continue
  fi
  if perl -0ne 'exit((/\r\n/ && /(?<!\r)\n/) ? 1 : 0)' "$file"; then
    :
  else
    echo "mixed line endings: $file" >&2
    mixed=1
  fi
done < <(git ls-files -z -- '*.java' '*.js' '*.json' '*.md' '*.xml' '*.yml' '*.yaml' '*.properties' '*.sh')

exit "$mixed"
