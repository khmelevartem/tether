# Sprint 14 · Раскопки в Саартале

**Направления:** .claude framework · publication · receiver · discovery · UI

## Состав

**Итог:** 3 из 5 задач выполнены полностью. Основную часть #195 поставили через #518, открытым остаётся прогресс в уведомлениях Android. Проектный адаптер #465 сняли с плана.

| # | Issue | Название | Тип | Размер | Итог |
| - | ----- | -------- | --- | ------ | ---- |
| 1 | [#465](https://github.com/khmelevartem/tether/issues/465) | Project-context adapter: decouple framework from repo-specific paths and conventions | infra | L | ❌ Снято с плана. [PR #516](https://github.com/khmelevartem/tether/pull/516) закрыт без слияния. |
| 2 | [#479](https://github.com/khmelevartem/tether/issues/479) | Manual DI in KMP — article on Habr and Medium | docs | M | ✅ Приняты тексты статей. [Коммит](https://github.com/khmelevartem/tether/commit/1414a6ce715edf587aa0c93dbbd426dced95126b) · [PR #485](https://github.com/khmelevartem/tether/pull/485) |
| 3 | [#195](https://github.com/khmelevartem/tether/issues/195) | Receiver UI: FileServer events, PeerCard inbound states, платформенные уведомления | feature | M | 🟡 Частично. Прогресс приёма в приложении и уведомления о завершении поставлены через #518. Прогресс в уведомлениях Android отслеживается в [#536](https://github.com/khmelevartem/tether/issues/536). [Коммит](https://github.com/khmelevartem/tether/commit/77238b06d88c9152e1ed946dd894630c1a360dbe) · [PR #532](https://github.com/khmelevartem/tether/pull/532) |
| 4 | [#326](https://github.com/khmelevartem/tether/issues/326) | Discovery: idle-expiry for /hello and fallback-channel peers | feature | S | ✅ Список устройств обновляется по результатам проверки доступности. [Коммит](https://github.com/khmelevartem/tether/commit/38c2145bb8ef9c74ca4abc49ec0485631de1543a) · [PR #511](https://github.com/khmelevartem/tether/pull/511) |
| 5 | [#222](https://github.com/khmelevartem/tether/issues/222) | Settings navigation surface — единый host для секций настроек на 4 платформах | feature | M | ✅ Появились общий вход в настройки и раздел передачи файлов. [Коммит](https://github.com/khmelevartem/tether/commit/8028aa2c92ca1e1d97d0f076114ce4da434923df) · [PR #487](https://github.com/khmelevartem/tether/pull/487) |

## Дополнительные результаты

- [#454](https://github.com/khmelevartem/tether/issues/454). Реализация и работа с документацией используют общий оркестратор. [Коммит](https://github.com/khmelevartem/tether/commit/d511f5f9) · [PR #490](https://github.com/khmelevartem/tether/pull/490)
- [#488](https://github.com/khmelevartem/tether/issues/488). В дорожной карте зафиксирована гипотеза о перемещении файлов после подтверждённой передачи. [Коммит](https://github.com/khmelevartem/tether/commit/f9db5667) · [PR #489](https://github.com/khmelevartem/tether/pull/489)
- [#491](https://github.com/khmelevartem/tether/issues/491). Внутренний цикл ревью задействует меньше ролей, полный состав работает на финальном проходе. [Коммит](https://github.com/khmelevartem/tether/commit/18655bb0) · [PR #493](https://github.com/khmelevartem/tether/pull/493)
- [#492](https://github.com/khmelevartem/tether/issues/492). Пустой список устройств показывает индикатор поиска. [Коммит](https://github.com/khmelevartem/tether/commit/dc9746ac) · [PR #495](https://github.com/khmelevartem/tether/pull/495)
- [#501](https://github.com/khmelevartem/tether/issues/501). Отчёт о прогрессе показывает результаты спринта вне исходного состава. [Коммит](https://github.com/khmelevartem/tether/commit/0c6d3aae) · [PR #502](https://github.com/khmelevartem/tether/pull/502)
- [#500](https://github.com/khmelevartem/tether/issues/500). Порядок шагов реализации задаёт сгенерированный манифест. [Коммит](https://github.com/khmelevartem/tether/commit/6285c4db) · [PR #503](https://github.com/khmelevartem/tether/pull/503)
- [#482](https://github.com/khmelevartem/tether/issues/482). Номер задачи виден в имени рабочей копии и ветки. [Коммит](https://github.com/khmelevartem/tether/commit/cca8fb83) · [PR #504](https://github.com/khmelevartem/tether/pull/504)
- [#508](https://github.com/khmelevartem/tether/issues/508). Правила разработки и ревью собраны в документации проекта. [Коммит](https://github.com/khmelevartem/tether/commit/5d36b411) · [PR #509](https://github.com/khmelevartem/tether/pull/509)
- [#498](https://github.com/khmelevartem/tether/issues/498). Добавлены ссылки на опубликованные статьи о Manual DI. [Коммит](https://github.com/khmelevartem/tether/commit/85d4d58) · [PR #524](https://github.com/khmelevartem/tether/pull/524)
- [#421](https://github.com/khmelevartem/tether/issues/421). Desktop UI запускается в нужном потоке Swing. [Коммит](https://github.com/khmelevartem/tether/commit/cdfb1a6f) · [PR #525](https://github.com/khmelevartem/tether/pull/525)
- [#483](https://github.com/khmelevartem/tether/issues/483). Выбор задачи учитывает работу, для которой ещё не открыт PR. [Коммит](https://github.com/khmelevartem/tether/commit/4b9ec45a) · [PR #529](https://github.com/khmelevartem/tether/pull/529)
- [#530](https://github.com/khmelevartem/tether/issues/530). Проектные инструкции, навыки и хуки перенесены в Codex. [Коммит](https://github.com/khmelevartem/tether/commit/8d7b17f6) · [PR #531](https://github.com/khmelevartem/tether/pull/531)
- [#518](https://github.com/khmelevartem/tether/issues/518). PR приёмника также добавил открытие полученных файлов (#512, #513), выбор папки сохранения (#223), индикацию в CLI (#514) и восстановление приёма на iOS (#515). [Коммит](https://github.com/khmelevartem/tether/commit/77238b06d88c9152e1ed946dd894630c1a360dbe) · [PR #532](https://github.com/khmelevartem/tether/pull/532)

## Что разблокирует

- Эпик публикации фреймворка #464 снят с плана вместе с адаптером #465, упаковкой #466 и материалами #467/#468.
- Общая навигация настроек #222 позволила подключить выбор папки сохранения #223. Новые разделы могут использовать ту же навигацию.

## Порядок мерджа

#465 || #479 ; (#222 || #326) → #195

`||` — параллельные ветки. #465 (`.claude/`) и #479 (`docs/` + внешняя публикация) изолированы от всего остального и друг от друга. #195 — точка схождения: делит `FileServerRoutes.kt` с #326 (событийный поток на `/upload` vs `/hello`-upsert) и `RootComponent` + `DeviceListScreen` с #222 (inbound-стейты PeerCard vs settings-child и шестерёнка в top bar). Поэтому #195 мержится строго после #222 и #326; сами #222 и #326 друг от друга независимы и идут параллельно.

## Связанные продуктовые спецификации

В PR #532 обновлены [сценарии передачи файлов](../product/features/file-transfer/spec.md), [UX-бриф передачи](../product/features/file-transfer/ux-brief.md), [спецификация списка устройств](../product/features/device-list/spec.md), [UX-бриф списка](../product/features/device-list/ux-brief.md) и [спецификация разрешений](../product/features/system/permissions/spec.md).
