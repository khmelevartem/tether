# Sprint 15 · Путь к Высокому Хротгару

**Направления:** discovery · pairing · publication · clipboard transfer

## Состав

| # | Issue | Название | Тип | Размер |
| - | ----- | -------- | --- | ------ |
| 1 | [#533](https://github.com/khmelevartem/tether/issues/533) | Reliable peer discovery on local networks | bugfix | L |
| 2 | [#10](https://github.com/khmelevartem/tether/issues/10) | Pairing — SAS handshake (commit-before-reveal) and confirm-before-trust, CLI flow | feature | L |
| 3 | [#497](https://github.com/khmelevartem/tether/issues/497) | Pairing UX brief — first-encounter and forget flows, plus forget in the spec | docs | M |
| 4 | [#437](https://github.com/khmelevartem/tether/issues/437) | Android release build signed and reproducible | infra | M |
| 5 | [#539](https://github.com/khmelevartem/tether/issues/539) | Manual clipboard text transfer to a trusted peer | feature | L |

Начало #539 зависит от авторизации запросов передачи в [#409](https://github.com/khmelevartem/tether/issues/409).

## Что разблокирует

- #10 и #497 снимают блокеры с диалога подтверждения сопряжения #11. #10 также снимает последний открытый блокер с шифрования канала #140.
- #437 закрывает требование к подписанной сборке для публикации Android в Google Play (#439).
- #539 даёт #474 общий путь доставки текста и ссылок из меню «Поделиться» на iOS.

## Порядок мерджа

Если исправление #533 затрагивает `FileServerRoutes.kt`, сначала влить #533, затем обновить ветку #10.
