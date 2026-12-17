# Итоговая тестовая стратегия СМП

## 1. Контекст и цель тестирования

СМП моделирует карточный платёж от терминала до решения эмитента. В течение семестра я проверял бизнес-правила сервисов по отдельности, затем их взаимодействие через HTTP, PostgreSQL и RabbitMQ. В конце проверил покупку под постоянной нагрузкой.

**Отличие от практики 2.** В [практике 2](../practice-2/test-strategy.md) стратегия задавала план проверок и их приоритеты. Стратегия практики 8 оценивает результат этого плана по фактическим данным. Здесь видно, какие требования подтверждены тестами, какие дефекты обнаружены и какие риски остались. Эту оценку подтверждают ссылки на тесты, баг-репорты, прогоны CI и нагрузочный отчёт. Например, для покупки сквозные тесты проверяют код ответа, резерв и запись в журнале. Одновременные покупки на границе дневного лимита остаются отдельным непроверенным сценарием.

На обычной сборке прошли [API-проверки](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/46130292501), [интеграционные тесты](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/43825785261) и [пять сквозных сценариев](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/47084212341). Готовность к выпуску по разделу 2 [тест-плана практики 2](../practice-2/test-plan.md) не подтверждена, поскольку для обеих моделей PICT нет результатов по каждой строке. API-тест также фиксирует повторное списание при повторе покупки с тем же STAN, которое остаётся риском R1.

## 2. Карта покрытия

Обозначения AUTH и CMS взяты из раздела «Требования ядра» в [тест-дизайне практики 2](../practice-2/test-design.md). Ссылки ведут к тестам и измерениям. Пустая ячейка означает, что для этого сочетания требования и уровня нет подтверждения.

| Требование или сервис | Unit | API | Интеграционные | E2E | Нагрузка |
|---|---|---|---|---|---|
| Gateway, формат запроса и ограничение частоты | [Валидация][valid], [лимитер][rate] | [Запросы][invalid], [429][429] | | | |
| CMS-01, CMS-07, выпуск и корректность PAN | [Лун][luhn] | [Выпуск][issue] | [Хранение и уникальность][repo] | | |
| AUTH-01 по AUTH-05, наличие, статус и срок действия карты | [Авторизация][auth] | [Отказы][declines] | | | |
| AUTH-06, AUTH-07, накопление лимитов | [Авторизация][auth] | [Лимиты][declines] | [Счётчики][limits] | [SC-003][sc3] | |
| AUTH-08, недостаточно средств | [Авторизация][auth] | [Код 51][declines] | | [SC-002][sc2] | |
| AUTH-09, CMS-08, покупка и резерв | [Авторизация][auth], [карта][card] | [Покупка][approved], [резерв][reserve] | [Цепочка][chain] | [SC-001][sc1] | [Поток покупок][load] |
| Card Management, повтор возврата | [Состояние резерва][rollback] | [Повтор по RRN][repeat] | | [SC-004][sc4] | |
| CMS-02 по CMS-06, чтение, изменение, удаление и генерация карт | [Генератор][generator] | [Чтение][cardget], [Список][cardlist], [Изменение][cardpatch], [Удаление][carddelete], [Генерация][cardgenerate] | [Репозиторий][repo] | | |
| Bin Lookup, определение эмитента | | [Маршрутизация BIN][bin] | | | |
| Terminal Simulator, запуск сценариев | | [Пакетный и непрерывный запуск][terminal] | | | [Непрерывный запуск][load] |
| Недоступность Merchant Acquirer | [Клиент][merchant] | [Ответ API при недоступности][down] | | [SC-005][sc5] | |
| Switch, доставка в Transaction Logger | [Публикация][route] | [Повтор запроса к Logger][dedup] | [Доставка][chain], [ошибка сообщения][poison] | [SC-001][sc1], [SC-003][sc3] | [Журнал и очереди][load] |
| Notification Service, события резерва и возврата | [Outbox][outbox] | | | [SC-001][sc1], [SC-004][sc4] | |
| Dashboard, статистика операций | | [Агрегации][dashboard] | | | |

## 3. Карта рисков

Вероятность оценена по сложности взаимодействий и наблюдениям в тестах. Двойное списание или зачисление считаю критическим ущербом. Потеря истории и отказ в обслуживании имеют высокое влияние. Первыми проверяю повтор покупки и возврата.

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Проверка |
|---|---|---|---|---|---|
| R1 | Повтор покупки после таймаута создаёт второй резерв | Высокая | Критическое | На обычной сборке два одинаковых запроса по 100 уменьшают баланс с 1000 до 800 | [D-13][d13], [shouldChargeTwiceWhenSameRequestIsRepeated][duplicate] |
| R2 | Повтор возврата дважды зачисляет сумму | Средняя | Критическое | При потере ответа клиент может повторить уже исполненный возврат | [ReservationTest][rollback], [SC-004][sc4], [BR-004][br4] |
| R3 | При отказе 51 клиент теряет доступ к средствам | Средняя | Критическое | Проверка баланса и создание резерва выполняются в разных сервисах | [SC-002][sc2], [BR-001][br1] |
| R4 | Две покупки по одной карте вместе превышают лимит | Средняя | Высокое | Параллельные операции конкурируют за одну строку расхода | [LimitUsageRepositoryIT][limits] и [SC-003][sc3] проверяют последовательность. Гонка не закрыта |
| R5 | Отказ теряется при доставке в журнал, поддержка не может разобрать спорную операцию | Средняя | Высокое | Ответ клиенту приходит независимо от записи сообщения потребителем | [SC-003][sc3], [BR-003][br3], [PoisonMessageIT][poison] |
| R6 | При росте потока задержки приводят к таймаутам и повторным запросам | Средняя | Высокое | В пробном запуске на 5 RPS все 10 соединений пула Authorization оказались заняты | [Нагрузочный smoke][load] и разбор пробного запуска |

## 4. Сводка дефектов

Все три дефекта из [отчёта по практике 7](../practice-7/e2e-report.md) воспроизвелись дважды на разных картах в учебной сборке с дефектами. Два дефекта получили Critical, один Major. После возврата к обычной сборке прошли все пять сценариев.

| Severity | Дефект | Ответ | Данные | Асинхронный след | Статус |
|---|---|---|---|---|---|
| Critical | [BR-001][br1], резерв при отказе 51 (SC-002) | Ожидаемый отказ 51 | При балансе 1000 создан резерв 1500, остаток −500 | В журнале отказ, при этом доставлено уведомление о резерве | Подтверждён 2/2 |
| Critical | [BR-004][br4], двойной возврат (SC-004) | Повтор вернул HTTP 200 вместо 409 | Два возврата на один RRN, баланс 11500 вместо 10000 | Два события возврата в outbox | Подтверждён 2/2 |
| Major | [BR-003][br3], пропуск отказа 61 (SC-003) | Ожидаемый отказ 61 | Баланс 9800, один резерв на 200 | За 5 секунд в поиске и БД видна только первая покупка | Подтверждён 2/2 |

Проверка одного ответа пропустила бы BR-001 и BR-003. При BR-004 проверка баланса показывает размер лишнего зачисления, а две строки возврата связывают его с повтором RRN.

## 5. Метрики

### Allure

Для [CI ветки practice-8](../../.github/workflows/ci.yml) настроена сборка общего артефакта `allure-report` из результатов JUnit 5 и TestNG. История предыдущего запуска восстанавливается из кэша ветки и попадает в Trend. В опубликованном отчёте Trend содержит две попытки запуска, `CI #19.1` и `CI #19.2`. В каждой прошли 321 модульный и 5 сквозных тестов. [Запуск CI](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/50032755595), [артефакт allure-report](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/50032755595/artifacts/17106033080).

![Allure Trend по двум локальным запускам](img/allure.png)

### Покрытие ветвей

Для каждого сервиса доля равна `covered / (covered + missed)` по корневому счётчику `BRANCH` из `jacoco.xml`. Ссылки в первом столбце открывают раздел Artifacts соответствующего запуска. Имена архивов JaCoCo указаны в заголовках столбцов. Для скачивания архивов GitHub требует вход в аккаунт.

| Запуск CI | Gateway (`jacoco-report-gateway`) | Switch (`jacoco-report-switch`) | Authorization (`jacoco-report-authorization`) | Card Management (`jacoco-report-card-management`) | Terminal Simulator (`jacoco-report-terminal-simulator`) | Merchant Acquirer (`jacoco-report-merchant-acquirer`) | Transaction Logger (`jacoco-report-transaction-logger`) |
|---|---:|---:|---:|---:|---:|---:|---:|
| [№14, 28.11](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/46130292470#artifacts) | 42,17 % | 90,28 % | 62,04 % | 36,53 % | Нет XML | Нет XML | Нет XML |
| [№15, 03.12](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/47080538496#artifacts) | 42,17 % | 90,28 % | 62,04 % | 36,53 % | Нет XML | Нет XML | Нет XML |
| [№17, 15.12](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/49595828471#artifacts) | 42,17 % | 90,28 % | 62,04 % | 36,53 % | Нет XML | Нет XML | Нет XML |
| [№19, 17.12](https://github.com/LektonSoftwareTestingCourse/PracticNikitaKapustkin/actions/runs/50032755595#artifacts) | 42,17 % | 90,28 % | 62,04 % | 36,53 % | 0 % | 0 % | 0 % |

У четырёх модулей с историей значения совпадают во всех запусках. Добавленные E2E работают с отдельными контейнерами, а JaCoCo в этой таблице измеряет JVM модульных тестов. У Card Management закрыто 80 из 219 ветвей, у Gateway 70 из 166. Все 10 ветвей `createFiltersPredicate` и все 8 ветвей `CircuitBreakerFilter.recordStatus` остались непроверенными. У Switch закрыто 65 из 72, но в `AuthorizationClient.rollback` осталась одна непроверенная ветвь из шести. Для платёжного сценария проверка ошибки отката важнее роста процента за счёт вспомогательных методов. В первых трёх запусках XML по Terminal Simulator, Merchant Acquirer и Transaction Logger отсутствовали. В запуске №19 отчёты есть по всем семи модулям. У Terminal Simulator, Merchant Acquirer и Transaction Logger под модульными тестами покрыто 0 из 104, 0 из 56 и 0 из 110 ветвей соответственно. Интеграционные тесты Logger выполняются отдельным профилем.

### Нагрузочный smoke

За 330 секунд [повторного прогона][load] на готовом стенде прошло 1 629 покупок. При заданных 5 RPS фактический поток составил 4,936 RPS и держался около цели без устойчивого провала. Клиентский p95 составил 85,6 мс, у Gateway 81 мс, доля ошибок 0 %. Все 1 629 записей найдены в журнале по одному разу, Ready оставался нулевым на отсчётах Prometheus. Насыщение пула Authorization, замеченное в пробном запуске во время сборки Dashboard, не повторилось.

## 6. Что осталось непроверенным

| Пробел | Причина | Остаточный риск |
|---|---|---|
| Одновременное списание на границе дневного лимита | SC-003 отправляет запросы последовательно, при нагрузке карты выбираются случайно | Два одобрения на сумму выше лимита могут остаться незамеченными |
| Повтор покупки после потери ответа | D-13 воспроизводит одинаковые запросы, момент разрыва после создания резерва не моделируется | Клиент не узнает об успешной покупке и повторит её |
| Все пары двух моделей PICT | Для наборов [Authorization](../practice-2/pict/cases.txt) и [Card Management](../practice-2/pict/card-management/cases.txt) нет сопоставления каждой строки с результатом | При нескольких причинах отказа система может выбрать неверный код |
| Накопление очереди за несколько часов | Измерялся короткий штатный поток при работающем потребителе | Небольшое отставание Logger может вырасти в длительную задержку |
| Отображение данных Dashboard в браузере | API-тесты проверяют ответы статистики и графиков | Оператор может увидеть устаревшие или неверно сгруппированные данные |

## 7. Рекомендации

1. **R1.** Согласовать ключ идемпотентности покупки и проверить повтор после потери первого ответа. Критерий исправления D-13 состоит в одном резерве и однократном расходе лимита по двум одинаковым запросам.
2. **R2.** Отправить два возврата одновременно по одному RRN. Проверить одну строку возврата, одно событие и исходный баланс. Это выявит повторное зачисление между чтением и сменой статуса резерва.
3. **R4.** При остатке лимита 1000 одновременно отправить две покупки по 600 по одной карте. Одно одобрение и один отказ 61 при суммарном расходе 600 подтвердят соблюдение лимита в этом сценарии.
4. **R5.** Остановить Logger на ограниченное время при постоянном потоке, затем восстановить его и сопоставить STAN с журналом. Время разгрузки очереди и число пропусков покажут, успевает ли потребитель восстановить историю операций.

[429]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/RateLimitApiTest.java
[valid]: ../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java
[rate]: ../../services/gateway/src/test/java/com/processing/gateway/ratelimit/InMemoryRateLimiterTest.java
[invalid]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionValidationApiTest.java
[luhn]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java
[issue]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardCreateApiTest.java
[repo]: ../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java
[auth]: ../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java
[declines]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/BusinessDeclineApiTest.java
[limits]: ../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java
[card]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java
[approved]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionApprovalApiTest.java
[reserve]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/ReserveApiTest.java
[chain]: ../../services/transaction-logger/src/test/java/com/processing/transactionlogger/integration/AuthorizationChainIT.java
[rollback]: ../../services/card-management/src/test/java/com/processing/cardmanagement/models/ReservationTest.java
[repeat]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/RollbackCardApiTest.java
[merchant]: ../../services/switch/src/test/java/com/processing/service/MerchantAcquirerClientTest.java
[down]: ../../services/api-tests/src/test/java/com/processing/apitests/resilience/MerchantSimulatorDownApiTest.java
[route]: ../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java
[dedup]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/LoggerIdempotencyApiTest.java
[poison]: ../../services/transaction-logger/src/test/java/com/processing/transactionlogger/integration/PoisonMessageIT.java
[outbox]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/OutboxEventProcessorImplTest.java
[dashboard]: ../../services/api-tests/src/test/java/com/processing/apitests/dashboard/DashboardApiTest.java
[duplicate]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/BusinessDeclineApiTest.java
[sc1]: ../../services/e2e-tests/src/test/java/com/processing/e2e/practice7/ProcessingE2eScenarios.java
[sc2]: ../../services/e2e-tests/src/test/java/com/processing/e2e/practice7/ProcessingE2eScenarios.java
[sc3]: ../../services/e2e-tests/src/test/java/com/processing/e2e/practice7/ProcessingE2eScenarios.java
[sc4]: ../../services/e2e-tests/src/test/java/com/processing/e2e/practice7/ProcessingE2eScenarios.java
[sc5]: ../../services/e2e-tests/src/test/java/com/processing/e2e/practice7/ProcessingE2eScenarios.java
[br1]: ../practice-7/e2e-report.md
[br3]: ../practice-7/e2e-report.md
[br4]: ../practice-7/e2e-report.md
[d13]: ../practice-5/api-test-report.md
[load]: load-report.md
[generator]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardGeneratorServiceTest.java
[cardget]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardGetApiTest.java
[cardlist]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardListApiTest.java
[cardpatch]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardPatchApiTest.java
[carddelete]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardDeleteApiTest.java
[cardgenerate]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/GenerateCardsApiTest.java
[bin]: ../../services/api-tests/src/test/java/com/processing/apitests/routing/BinLookupApiTest.java
[terminal]: ../../services/api-tests/src/test/java/com/processing/apitests/simulator/TerminalSimulatorApiTest.java
