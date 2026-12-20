#!/usr/bin/env bash
# PreToolUse hook: injects a short technical checklist before `git commit`.
# Reads tool input JSON from stdin, writes hookSpecificOutput JSON to stdout.

set -euo pipefail

cmd=$(python3 -c 'import json, sys; print(json.load(sys.stdin)["tool_input"]["command"])')

case "$cmd" in
  *"git commit"*) ;;
  *) exit 0 ;;
esac

read -r -d '' CHECKLIST <<'EOF' || true
Pre-commit checklist (быстрая проверка перед `git commit`):

- [ ] правки в активном рабочем дереве и в ветке задачи
- [ ] новый код в `commonMain`, если не нужен platform API → docs/engineering/architecture-principles.md
- [ ] правильный source set / hierarchy (`jvmMain` > android+desktop, `appleMain` > ios) → docs/engineering/modules.md
- [ ] DI: компонент зарегистрирован и резолвится через граф, без ручных `new`/`object` → docs/engineering/dependency-injection.md
- [ ] UI/state — по слоям presentation, без бизнес-логики во вьюхах → docs/engineering/presentation-layer.md
- [ ] покрытие тестами: ≥70% для общей логики, ≥90% для алгоритмов → docs/engineering/testing.md
- [ ] комментарии минимальны (приватные методы вместо пояснений)
- [ ] долгоживущие артефакты (docs, `.agents/**`, `.codex/**`, `AGENTS.md`, KDoc, комментарии) следуют правилам письма → docs/engineering/long-lived-artifacts.md
- [ ] странное поведение платформы? — сначала загляни в `docs/knowledge/`

Сомневаешься в архитектурном решении — открой соответствующий файл из `docs/engineering/` прежде чем коммитить.
EOF

# Emit additionalContext for the model.
python3 - "$CHECKLIST" <<'PY'
import json, sys
ctx = sys.argv[1]
print(json.dumps({
    "hookSpecificOutput": {
        "hookEventName": "PreToolUse",
        "additionalContext": ctx,
    }
}))
PY
