# Sprint 7 — Notification Service | الخطة والمرجع التقني

> **Status: CANONICAL IMPLEMENTATION REFERENCE — Phases 1–7 implemented. Controlled Brevo delivery and the real Booking/Stripe Sandbox → Gmail flow were verified with explicit user approval. See section 23 for the latest operational evidence; earlier phase reports are historical. Production deployment is not claimed.**
>
> Foundation, durable ingestion, minimal Auth contact API, five templates, reliable delivery and explicit REAL_SMTP configuration are implemented. Sections 18–22 preserve the evidence and authorization boundaries of their original rounds; they do not override the subsequent controlled operations recorded in section 23.
>
> **Current boundary:** credentials and private local configurations stay outside Git and packaged JARs. Automated tests use isolated infrastructure. Past approval for a controlled send is not authorization for additional live sends. Production rollout, broad recipient delivery and complete domain/DNS validation remain outside this development milestone.
>
> **Updated:** 2026-12-06, Asia/Amman. **Branch:** `sprint/7-notification-service`.
>
> **Authority:** current source and [Sprint 6 Canonical Reference](../SPRINT-6/SPRINT6_REFERENCE.md), especially section 15. This is the single Sprint 7 planning reference. Update implementation status and actual test evidence here as work progresses.

## English Executive Summary

Sprint 7 introduces an independent, email-only Notification Service. It consumes the five existing Booking and Payment events, durably records an inbox entry and one email intent in the same PostgreSQL transaction, and acknowledges the Kafka offset only after that transaction has committed. Invalid records are durably quarantined before their offsets are acknowledged.

Kafka keys and values are consumed as raw bytes. UTF-8 decoding, JSON parsing and contract validation occur inside application-controlled processing, so malformed JSON cannot bypass the quarantine path through a framework JSON deserializer. Database failures escape processing and are retried without successful recovery, offset acknowledgement or log-and-skip behavior.

An independent worker resolves the recipient through a narrowly protected Auth contact endpoint and sends email outside database transactions. PostgreSQL claims, leases and fresh lock tokens protect local ownership. `PREPARING` means SMTP has not started; a committed `SENDING` marker precedes the SMTP call. Expired preparation can be retried. Ambiguous sending becomes `UNKNOWN` and is never automatically resent. Manual review is required to resolve uncertain acceptance.

Current delivery modes are **LOCAL_MAILPIT** (default) and **REAL_SMTP** (explicit opt-in). Consumer/delivery remain independently disabled by default. REAL_SMTP requires credentials, verified-sender attestation, mandatory hostname-verified TLS, one exact allowlisted recipient, a distinct destination and fixed UTC cutoff. A new Notification-only V3 table pins endpoint/TLS/sender/cutoff to each real destination before ingestion/delivery starts. Existing local-mailpit rows are never promoted. Exact original persisted event time handles delayed records and PostgreSQL precision safely. Retries retain recipient/content/Message-ID; ambiguity remains UNKNOWN. Automated verification uses isolated SMTP infrastructure; later user-approved Brevo/Gmail checks and the real application Sandbox E2E are recorded separately in section 23.

Scope includes PostgreSQL/Flyway, durable consumer idempotency, notification intent persistence, five templates, minimal SERVICE authentication changes in Auth, safe SMTP delivery, Mailpit E2E, one controlled real SMTP integration and meaningful failure tests. Booking and Payment contracts and business behavior remain unchanged. There is no exactly-once email guarantee, in-app notification feature, SMS, Redis, new financial workflow, broad production rollout or full bounce-processing subsystem.

## Reading Map | خريطة القراءة

1. [Goal and boundaries](#s01)
2. [Current repository assessment](#s02)
3. [Architecture and transaction boundaries](#s03)
4. [Kafka ingestion and error handling](#s04)
5. [Database and quarantine idempotency](#s05)
6. [Auth contact resolution](#s06)
7. [Email state machine and worker](#s07)
8. [Manual UNKNOWN recovery](#s08)
9. [Startup, offsets and historical events](#s09)
10. [Five event contracts and email wording](#s10)
11. [Concurrency and failure matrix](#s11)
12. [Implementation phases and acceptance criteria](#s12)
13. [Meaningful test plan](#s13)
14. [Implemented file map](#s14)
15. [Local operations and observability](#s15)
16. [Completion criteria and limitations](#s16)
17. [Decision register and references](#s17)
18. [Phase 1 implementation and verification evidence](#s18)
19. [Phase 2 implementation and verification evidence](#s19)
20. [Current implementation, operations, E2E scope and regression evidence](#s20)
21. [Phase 7 SMTP modes, safety, migration, verification and live-provider gate](#s21)
22. [Brevo first-email preparation — NO live send authorized](#s22)
23. [Controlled live verification and frontend handoff](#s23)

<a id="s01"></a>
## 1. Goal and Boundaries | شو بدنا ننجز؟

Sprint 6 حفظت حقائق الحجز والدفع مع Outbox بنفس المعاملة، ثم نشرتها إلى Kafka بأسلوب at-least-once. Sprint 7 تبدأ بعد هذه النقطة: تستقبل الحقيقة، تحفظ طلب إشعار دائم، ثم تحاول إبلاغ المستخدم بالبريد.

نفرّق بين ثلاث نتائج:

| النتيجة | معناها |
|---|---|
| Event accepted | حفظنا الحدث وطلب الإشعار أو قرار استبعاده بشكل دائم |
| Email accepted by SMTP | خادم SMTP قبل الرسالة؛ الحالة المحلية تصبح `SENT` بعد تثبيت النتيجة |
| Delivered / read | وصول البريد لصندوق المستخدم أو قراءته؛ خارج ضمانات Sprint 7 |

### In scope

- Email فقط؛ Mailpit للتطوير وإثبات reliability أولًا، ثم Phase 7 مستقلة لربط مزود SMTP حقيقي واحد وإرسال اختبارات محدودة إلى عنوان Gmail allowlisted بعد الموافقة.
- استهلاك `booking.events.v1` و`payment.events.v1` بالعقود الحالية.
- Notification-owned PostgreSQL database، وFlyway من أول يوم.
- Durable inbox deduplication، notification intents، quarantine، leases وfencing.
- جلب contact من Auth عبر endpoint داخلية محدودة الصلاحيات.
- SMTP timeouts، safe retries، restart recovery، وmanual review للنتائج الغامضة.
- Integration tests حقيقية وتوثيق للتشغيل والتشخيص.
- المرحلة النهائية المخططة تشمل provider configuration، SMTP authentication/TLS، sender/domain verification وSPF/DKIM/DMARC حيث تنطبق، وضوابط تمنع historical/Mailpit backlog من real sending.

### Boundaries

- Booking وPayment تبقيان مصدر الحقيقة التجارية والمالية.
- Payment → Booking confirmation تبقى synchronous كما هي.
- لا تعديل على event contracts أو Booking/Payment business logic أو migrations المطبقة.
- لا Stripe calls أو refunds أو seat commands داخل Notification.
- لا in-app notifications، SMS، Redis، generic messaging framework، Kafka transactions أو خدمة Publisher جديدة.
- لا broad production rollout أو separate email microservice أو generic provider framework أو admin dashboard أو full delivery/bounce-tracking subsystem. Real SMTP integration المحدودة تدخل Phase 7 فقط.
- لا baseline أو migration أو تعديل لقاعدة Windows `payment_db`.

**قاعدة مهمة:** تعطل البريد لا يلغي حجزًا ولا يغير نجاح دفع ولا يبدأ refund.

<a id="s02"></a>
## 2. Current Repository Assessment | الموجود فعليًا

المراجعة الحالية وجدت:

| الجزء | المصدر الحالي | أثره على الخطة |
|---|---|---|
| Booking/Payment Publishers | implemented in Sprint 6 | نستهلك العقود الموجودة؛ لا نعيد تنفيذ المنتجين |
| Notification module | Phases 1–4 implemented | ingestion/contact/delivery independent opt-ins; local Mailpit only |
| Services registration | [services/pom.xml](../../services/pom.xml) | نضيف module هنا؛ root Maven يجمع `services` أصلًا |
| Development Kafka | [infra/dev/compose.yml](../../infra/dev/compose.yml) | نعيد استخدام Kafka الحالية والـtopics الحالية |
| Auth contact | `User.email` و`User.status` موجودتان | المصدر المناسب للعنوان والأهلية الحالية |
| Dedicated contact API | `GET /internal/users/{userId}/notification-contact` implemented | minimal response; notification-service SERVICE identity only |
| Auth JWT filter | [JwtTokenValidator.java](../../services/auth-service/src/main/java/com/project/authservice/config/JwtTokenValidator.java) | narrow internal SERVICE branch; CUSTOMER auth preserved; SERVICE tokens rejected from user refresh |
| Existing service JWT pattern | [InternalTokenProvider.java](../../services/payment-service/src/main/java/com/project/paymentservice/security/InternalTokenProvider.java) | نلتزم بالنمط الحالي: `sub`, `role=SERVICE`, `type=SERVICE`, short expiration |
| Email/flight details in events | غير موجودة | لا نضيف حقولًا خيالية للقوالب ولا نقرأ قواعد خدمات أخرى مباشرة |

الـsource هو المرجع لأي تفاصيل dependency أو API أثناء التنفيذ. `pom.xml` الحالية تدير **Spring Boot 4.1.0**. تم تنفيذ `mvn -pl services/booking-service -am dependency:tree -Dincludes=org.springframework.kafka:spring-kafka,org.apache.kafka:kafka-clients -DskipTests` وتأكدت **Spring Kafka 4.1.0** و**Kafka client 4.2.1**. Notification تستخدم starter دون Kafka version override.

تم فحص JAR الفعلية بـ`javap`: constructor ذات recoverer/backoff/backoff-handler، و`setAckAfterHandle`, `setCommitRecovered`, `setSeekAfterError`, `setClassifications` موجودة، و`ContainerPausingBackOffHandler` تحتاج `ListenerContainerPauseService`. أُعيد فحص Maven/JAR في Phase 2، والـconfiguration الفعلية تستخدم هذه APIs. لم نضف Kafka version override. نعيد الفحص إذا تغير parent؛ رابط docs وحده لا يحدد النسخة.

<a id="s03"></a>
## 3. Architecture and Transaction Boundaries

```mermaid
flowchart TD
    B[Booking Outbox Publisher] --> K[Kafka: existing topics]
    P[Payment Outbox Publisher] --> K
    K --> C[Raw-byte Record Listener]
    C --> V[Decode / Parse / Validate]
    V --> I[TX: consumed event + email intent]
    V --> Q[TX: rejected record]
    I --> ACK[After COMMIT: acknowledge Kafka offset]
    Q --> ACK
    I --> DB[(notification_db)]
    Q --> DB
    DB --> W[Email Delivery Worker]
    W --> CL[Claim PREPARING + COMMIT]
    CL --> AUTH[Reuse saved snapshot / Auth if absent]
    AUTH --> PREP[Persist prepared message and SENDING + COMMIT]
    PREP --> SMTP[SMTP: Mailpit first / approved provider in Phase 7]
    SMTP --> RESULT[Short fenced result transaction]
    RESULT --> DB
```

### Consumer boundary

`Listener → transaction service → COMMIT → return → Kafka ACK`.

الـlistener نفسها لا تحمل DB transaction تشمل ACK. تستدعي Spring-managed transaction service عبر proxy منفصلة. رجوع الخدمة بنجاح يعني أن COMMIT انتهت؛ بعدها فقط تثبّت offset على consumer thread نفسها.

### Delivery boundary

1. claim قصيرة داخل DB؛ ثم COMMIT.
2. إذا لا توجد snapshot محفوظة، Auth HTTP lookup خارج DB transaction؛ غير ذلك نستخدم snapshot نفسها دون lookup جديد.
3. استعمال snapshot المحفوظة إن كانت موجودة؛ وإلا تجهيز القالب والمستلم لأول مرة. حفظها مع `SENDING` داخل معاملة fenced قصيرة؛ ثم COMMIT.
4. SMTP خارج DB transaction.
5. تثبيت النتيجة بمعاملة fenced قصيرة.

**COMMIT BEFORE NETWORK** تنطبق على HTTP وSMTP، وتثبيت Kafka offsets يحصل أيضًا بعد انتهاء معاملة ingestion. لا توجد معاملة موزعة تجعل PostgreSQL وKafka وSMTP commit واحدة.

<a id="s04"></a>
## 4. Kafka Ingestion and Error Handling | القرار المحدد

### 4.1 Deserialization

| الإعداد | القرار |
|---|---|
| Key deserializer | `ByteArrayDeserializer` |
| Value deserializer | `ByteArrayDeserializer` |
| Listener signature | `ConsumerRecord<byte[], byte[]>` مع `Acknowledgment` |
| Framework JSON conversion | لا تحويل JSON/POJO قبل دخول listener |
| Processing | strict UTF-8 decoding، JSON parsing، ثم envelope/payload validation داخل التطبيق |
| Listener mode | synchronous record listener؛ نبدأ بـconcurrency 1 و`max.poll.records=1` |
| Auto commit | `enable.auto.commit=false` |
| Acknowledgement | `MANUAL_IMMEDIATE`، على consumer thread، بعد DB COMMIT |
| Commit ordering | `asyncAcks=false` وsynchronous offset commits |
| Assignment offset commits | `AssignmentCommitOption.NEVER`؛ لا commit عند assignment قبل persistence |

**Implemented Phase 2:** `NotificationKafkaConfiguration` تبني factory مخصصة مع `ByteArrayDeserializer` للـkey/value، وتفرض safety settings حتى لو وضعت Boot consumer properties متعارضة. listener وfactory موجودتان فقط مع `notification.consumer.enabled=true`. الـfactory المخصصة تبدأ صراحة عند التفعيل؛ إعداد Boot العام `listener.auto-startup=false` يبقى للـdefault factory غير المستخدمة هنا.

هيك malformed JSON، invalid UTF-8، null value/tombstone، أو key غير صالحة توصلنا كـraw bytes قبل فحص العقد. نقدر نحفظها في quarantine حتى لو لم نستخرج `eventId` إطلاقًا. لا نعتمد على JSON deserializer قد تفشل قبل استدعاء التطبيق.

هذا يحل أخطاء محتوى الرسائل. أعطال broker/fetch أو corruption لا تتيح Kafka تسليم سجلها للتطبيق تحتاج تشخيص container/client؛ لا ندّعي أن quarantine تعالج record لم يصل أصلًا.

### 4.2 Validation and persistence

نفصل parsing/validation عن persistence لكي لا نلتقط DB exception ونصنفها كـinvalid event.

| النتيجة | المعاملة المطلوبة قبل ACK |
|---|---|
| Valid new event | `consumed_events` + `email_notifications` بنفس المعاملة |
| Valid exact duplicate | التأكد من النسخة الملتزمة المطابقة؛ لا إنشاء طلب ثانٍ |
| Malformed / unsupported / identity conflict | حفظ `rejected_messages` أو التأكد من وجود سجل quarantine مطابق وملتزم |
| Any DB failure, including COMMIT failure | exception للخارج؛ لا ACK |

الفحص يشمل الحقول الثمانية، `schemaVersion=1`، `payload` كـJSON object، event type/producer/topic/aggregate compatibility، `key=aggregateId`، ومطابقة هوية payload للعقد. التكرار يقارن المحتوى الدلالي؛ اختلاف whitespace أو ترتيب JSON fields لا يصنع conflict.

الـvalidator تستخدم Spring-managed Jackson reader مع strict duplicate-key detection وfailure on trailing tokens. حقول envelope/payload للـv1 exact؛ unknown fields تُحفظ في quarantine بدل تجاهل بيانات غير ممثلة في المقارنة. UUIDs تُفحص بصيغتها الكاملة؛ timestamps UTC ضمن السنوات 0001–9999، ووقت confirmed/succeeded/refunded يطابق occurredAt حسب factories الحالية. expiresAt مستقلة عن وقت انتهاء المعالجة. amount decimal string غير سالبة وبحد طول 100، وcurrency ثلاث uppercase letters؛ لا إعادة تحقق مالي عبر Stripe. escaped NUL/unpaired surrogate ترفض قبل JSONB persistence حتى لا تتحول إلى SQL poison retry.

المقارنة الدلالية توحّد تمثيل UUIDs وUTC instants وdecimal amount في نسخة مقارنة مستقلة، وتستخدم JSONB equality. `payload` الأصلية تبقى محفوظة دون استبدالها بالنسخة الموحّدة؛ تمثيل `125.00` يبقى كما وصل أول مرة، مع اعتبار `125.000` replay ماليًا مطابقًا لنفس الحدث.

### 4.3 Exact error-handler policy

- `DefaultErrorHandler` مخصص لهذا listener.
- `FixedBackOff`: ثانية بين محاولات ingestion، مع `UNLIMITED_ATTEMPTS`.
- `ContainerPausingBackOffHandler` لإبقاء polling/liveness أثناء الانتظار.
- `seekAfterError=true` لإعادة السجل غير المعالج وما بعده حسب سلوك container.
- `ackAfterHandle=false` و`commitRecovered=false`.
- تصنيف exceptions الخارجة من listener كـretryable، بما فيها wrapped persistence/commit failures؛ لا نترك تصنيفًا fatal افتراضيًا يؤدي إلى recoverer تتجاوز السجل.
- recoverer دفاعية ترمي exception إذا استُدعيت؛ لا logging-only recovery ولا مسار returning-success بلا persistence.
- invalid content تعالجها listener عبر quarantine transaction، وليست exception نستنفد لها retries ثم نتجاهلها.
- unexpected processing exceptions تبقى retryable ومرئية للتشخيص حتى إصلاح سببها؛ لا تُحوّل تلقائيًا إلى malformed input.

تثبيت هذه الإعدادات لا يغني عن اختبار offset الفعلية. معيارنا أن DB failure، حتى بعد عدد كبير من المحاولات، لا تسمح بتجاوز السجل باعتباره successfully recovered.

راجع [Spring Kafka 4.1 error handling](https://docs.spring.io/spring-kafka/reference/4.1/kafka/annotation-error-handling.html). هذا الرابط مساعد بعد التأكد من Maven/JAR الفعليتين، وليس سببًا لتثبيت إصدار يدوي. الـframework تدعم recover/skip؛ لذلك سنضبط السلوك بدل الاعتماد على logging recoverer الافتراضية.

<a id="s05"></a>
## 5. Database, Flyway and Quarantine Idempotency

قاعدة مستقلة `notification_db`، مع Flyway `V1__create_notification_schema.sql` كما أُنشئت في Phase 1، و`V2__add_semantic_event_envelope.sql` في Phase 2. التنفيذ يستخدم `JdbcTemplate` ومعاملات قصيرة. لا baseline لقاعدة قديمة، ولا وصول مباشر إلى Auth/Booking/Payment databases.

### 5.1 Proposed tables

| Table | Important fields | Constraints / indexes |
|---|---|---|
| `consumed_events` | `event_id`, event type/version/producer, aggregate type/id, `occurred_at`, original `payload`, `semantic_envelope`, topic/partition/offset, `received_at` | PK `event_id`؛ inbox تعني حفظ الحقيقة محليًا، لا نجاح SMTP |
| `email_notifications` | `notification_id`, `event_id`, `user_id`, template/version, immutable `destination_id`, recipient/content snapshot, stable `message_id`, status, attempts, `next_attempt_at`, `lock_token`, `locked_until`, timestamps, safe error code, manual review fields | FK إلى inbox؛ `UNIQUE(event_id)`؛ index للـdue PENDING؛ index للـexpired active leases |
| `rejected_messages` | topic, partition, offset, raw key/value bytes, safe reason code, received/rejected time, optional extracted `event_id` | `UNIQUE(topic, partition_id, offset_value)`؛ raw payload لا يحتاج أن يكون valid JSON |

كل وقت persisted يستخدم `timestamptz` وUTC. نضيف CHECK constraints للحالات، attempt counters، وتناسق active ownership fields. uniqueness تخص Event ID المستقرة؛ لا نعتمد على Kafka offset لمنع تكرار valid events.

`UNIQUE(event_id)` في `email_notifications` مناسبة لنطاقنا: Email واحدة لكل حدث. تغيير template version لا يسمح بإرسال Email جديدة لنفس الحدث تلقائيًا.

**Phase 2 schema refinement:** V2 تضيف `semantic_envelope JSONB` وقيد object-type CHECK فقط، دون تغيير V1. هذا يحفظ أساس مقارنة الحقول الثمانية كاملة، بما فيها timestamp nanoseconds التي لا تمثلها `timestamptz` بدقة كاملة. لا نعتمد على rounded typed time لمقارنة هوية replay. كل insert من consumer تكتب المقارنة مع original payload وintent بنفس transaction.

V2 لا تختلق أصلًا للـlegacy/manual inbox rows؛ تبقى `semantic_envelope=NULL` لها دون حذف أو تعديل بياناتها. إذا أُعيد eventId لها، يُحفظ `LEGACY_INBOX_UNVERIFIABLE` في quarantine ولا يُنشأ intent آخر. هذا احتياط توافق لصفوف خارج consumer الجديدة؛ Phase 1 لم تحتوِ ingestion أصلًا. اختبار migration يثبت fresh V1/V2 وترقية V1 populated إلى V2 مع بقاء البيانات.

Phase 2 تحفظ `template_code=eventType`، `template_version=1`، destination محلية وMessage-ID مستقرة عند أول insert. `recipient_email` وcontent/prepared fields تبقى NULL وstatus PENDING؛ لا Auth lookup أو template rendering أو إرسال.

### 5.2 Repeat invalid records

نستخدم insert مع conflict handling على topic/partition/offset. أول معاملة تحفظ السجل؛ repeat بعد crash أو offset failure تتأكد من السجل الموجود ولا تنشئ نسخة ثانية، ثم ACK بعد انتهاء المعاملة.

الـunique constraint نفسها تحسم concurrent inserts. لا نستبدل raw evidence الأصلية أثناء replay. same `eventId` بمحتوى مختلف على offset أخرى ينتج quarantine entry مستقلة، دون تعديل inbox أو طلب البريد الأصلي.

إذا أعيدت نفس coordinates بbytes مختلفة، يرفض التنفيذ ACK بـ`QUARANTINE_COORDINATE_CONFLICT` بدل overwriting للأدلة. DB errors أثناء الحفظ أو COMMIT تخرج كـretryable persistence failure، ولا تدخل invalid-content path. أخطاء PostgreSQL قد تحتوي failing row؛ listener لا تمرر هذه التفاصيل إلى Kafka error logs.

نحفظ bytes اللازمة للتحقيق ضمن حدود حجم Kafka المعتمدة، مع صلاحيات DB محدودة ودون تسجيلها في logs. لا نحذف inbox أو quarantine تلقائيًا في Sprint 7؛ سياسة retention تحتاج تحديد replay horizon أولًا.

### 5.3 Schema safety

- Flyway وحدها تنشئ Notification tables؛ لا `ddl-auto=update`.
- إن أضيف JPA لاحقًا، تكون schema validation دون auto-update.
- Migration tests على disposable PostgreSQL، مع نفس major المستخدمة في dev.
- لا تشغيل migration على Windows `payment_db` أو أي existing business database.

<a id="s06"></a>
## 6. Auth Contact Resolution | أقل تغيير آمن

### 6.1 Internal contract

`GET /internal/users/{userId}/notification-contact`

يرجع `userId` و`status`، وemail عندما الحساب مؤهل. لا password hash أو verification token أو صلاحيات إدارية أو تفاصيل profile إضافية. الأهلية لهذه المرحلة: `status == ACTIVE` وعنوان صالح شكليًا.

`PENDING_VERIFICATION` و`SUSPENDED` موجودتان في نموذج Auth الحالي. لا نخترع `emailVerified` field أو preferences subsystem غير موجودة.

**Explicit domain decision:** نحافظ على سياسة الخطة الحالية: **ACTIVE فقط لكل الأحداث الخمسة، بما فيها PaymentSucceeded وPaymentRefunded**. الحساب غير النشط ينتج intent محفوظة `SKIPPED / ACCOUNT_NOT_ELIGIBLE`؛ ليست failure مالية ولا فقدانًا للحدث، ولا تُرسل تلقائيًا عند إعادة تفعيل الحساب. هذا قرار نطاق مقصود لتجنب توسيع قواعد أهلية Auth، وليس ادعاء أن financial notices غير مهمة. أثره أن suspended user قد لا تستلم refund notice بالبريد. السماح للمالية رغم التعليق يحتاج قرارًا مستقلًا يحدد أهلية البريد وإثبات التحقق منه؛ Auth الحالية لا تملك verified-email flag مستقلة نقدر نفترضها. لا يُنفّذ هذا القرار داخل Phase 1.

### 6.2 Minimal SERVICE authentication changes

نضيف branch محدودة لمسار contact الداخلي في `JwtTokenValidator` الحالية، مع helper للتحقق من claims في `JwtProvider`، وقاعدة authorization محددة في `SecurityConfig`.

الـSERVICE token تتبع النمط الحالي:

- signature verified باستخدام مفتاح JWT المُعد للخدمات؛ لا قراءة claims غير موثقة بالتوقيع.
- `sub=notification-service`.
- `role=SERVICE` و`type=SERVICE` معًا.
- `exp` مطلوبة وصالحة؛ Notification تولد token قصيرة العمر، 60 ثانية، لكل request.
- internal service principal لا تمر عبر `loadUserByUsername(email)`.
- فقط الـGET endpoint المحددة مخولة لهذه الهوية؛ باقي internal paths غير المضافة تبقى مرفوضة.

نحافظ على فرع CUSTOMER/ADMIN الحالي وصيغة user JWT الحالية؛ لا نطلب `type=SERVICE` أو claim جديدة من user tokens. SERVICE identity لا تحصل على CUSTOMER أو ADMIN access ولا fallback عبر حساب مستخدم.

الاختبارات تفحص signature/expiry/claims والـHTTP authorization الفعلية؛ OpenAPI description وحدها لا تمنح حماية.

### 6.3 Contact outcome policy

| Auth result | Notification behavior |
|---|---|
| `200`, matching user, ACTIVE, valid email | persist recipient/template snapshot قبل SMTP |
| `200`, inactive account | `SKIPPED / ACCOUNT_NOT_ELIGIBLE`؛ لا SMTP ولا automatic retry |
| `404 USER_NOT_FOUND` | `FAILED / USER_NOT_FOUND`؛ لا SMTP؛ مراجعة البيانات قبل manual requeue |
| Invalid email or mismatched/malformed contact response | `FAILED` بسبب محدد؛ لا تخمين عنوان أو SMTP retry |
| `401` or `403` | `FAILED / AUTH_CONTACT_UNAUTHORIZED` مع operational error؛ لا fallback، ولا hot retry loop؛ بعد إصلاح الإعداد يمكن manual requeue بأمان قبل الإرسال |
| Timeout, connection failure, `429`, `5xx` | durable backoff وإعادة `PENDING`؛ SMTP لم تبدأ |

للأعطال المؤقتة: backoff تصاعدي bounded مع jitter، مقترح 5 ثوانٍ إلى 5 دقائق. لا نسقط الطلب بعد عدد صامت من المحاولات؛ يبقى ظاهرًا كطلب مؤجل حتى التعافي أو تدخل موثق.

Email validation تؤكد syntax فقط، ولا تعد بوصول الرسالة. عند أول تجهيز ناجح نحفظ snapshot للمستلم والقالب. **إذا `prepared_at` موجودة، safe SMTP retry تستخدم نفس recipient والـsubject/body وtemplate version وMessage-ID المحفوظة، دون Auth lookup جديد أو re-render**، حتى بعد `SENDING → PENDING → PREPARING` أو restart. Auth lookup مطلوب فقط قبل وجود snapshot. تغيير المستلم أو المحتوى يحتاج manual review موثقة تثبت عدم وجود uncertain send؛ لا silent replacement. هذه سياسة عنوان وقت التجهيز الأول، لا وقت وقوع الحدث.

<a id="s07"></a>
## 7. Email State Machine and Worker

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> PREPARING: Claim + fresh token + COMMIT
    PREPARING --> PENDING: Safe transient failure / expired preparation
    PREPARING --> SKIPPED: Ineligible / explicit non-send decision
    PREPARING --> FAILED: Definitive preparation problem
    PREPARING --> SENDING: Snapshot + send marker + COMMIT
    SENDING --> SENT: SMTP acceptance + fenced COMMIT
    SENDING --> PENDING: Confirmed retryable rejection
    SENDING --> FAILED: Confirmed permanent rejection
    SENDING --> UNKNOWN: Ambiguous outcome / expired sending lease
    UNKNOWN --> SENT: Manual proof of acceptance
    UNKNOWN --> PENDING: Explicit audited manual retry
    UNKNOWN --> SKIPPED: Manual decision to suppress
```

### 7.1 Meaning of each state

| State | Meaning |
|---|---|
| `PENDING` | durable work waiting for an eligible attempt |
| `PREPARING` | worker owns a lease؛ SMTP has not started |
| `SENDING` | send intent committed؛ SMTP may have started or completed |
| `SENT` | SMTP acceptance established and recorded، including proven manual resolution |
| `FAILED` | definitive problem requiring correction or decision |
| `UNKNOWN` | provider acceptance uncertain؛ automatic resend forbidden |
| `SKIPPED` | explicit non-send decision محفوظة بسبب واضح |

### 7.2 Claim, fencing and network boundaries

- claim candidates: due `PENDING` rows matching the configured immutable destination، باستخدام `FOR UPDATE SKIP LOCKED`.
- نبدأ بـbatch size 1 لتبسيط lease/network budgeting؛ التوسيع لاحقًا يحتاج اختبار الميزانية.
- claim تضع `PREPARING`، fresh per-claim UUID token وlease، ثم COMMIT.
- قبل بدء SMTP، نعمل fenced transition إلى `SENDING` بشرط token/status والـpreparation lease الصالحة؛ نحفظ المحتوى والمستلم ونجدد lease لتغطي SMTP budget، ثم COMMIT.
- إذا فشلت أو كانت COMMIT الانتقال إلى `SENDING` غامضة، لا نبدأ SMTP من ذلك الاستدعاء؛ تبقى الحالة قابلة للفحص وrecovery المحافظة.
- كل result update تفحص الحالة والـtoken؛ lost ownership تمنع الكتابة والبدء الجديد في الإرسال.
- أي caller عليها ambient DB transaction تُرفض قبل network path؛ نثبت ذلك بالاختبار.

للـHTTP وSMTP connection/read/write timeouts محددة. lease تغطي الميزانية الكاملة للمحاولة ومعاملات DB وmargin، وليس read timeout واحدة. scheduler لا تتداخل داخل instance نفسها، والعمل موزع بين instances بالـDB claims.

### 7.3 Safe retry versus ambiguity

فشل مؤكد قبل تسليم الرسالة أو SMTP rejection مؤقتة مؤكدة يسمح بـretry. رفض دائم مؤكد يصبح `FAILED`. أي حالة لا نستطيع إثبات عدم قبولها تصبح `UNKNOWN`؛ لا نصنفها آمنة بناءً على Java exception class عامة مثل `MailSendException` فقط.

كل notification تستهدف recipient واحدة؛ لا To/CC متعددة توسع مشكلة partial acceptance.

إذا SMTP ACK نجحت ثم فشل result update، لا نرجع مباشرة إلى `PENDING` ولا نستدعي SMTP مرة ثانية. يمكن إعادة تثبيت نفس النتيجة/قراءة الحالة بشكل محدود دون إرسال. إذا بقيت النتيجة غير محسومة، expired `SENDING` تصبح `UNKNOWN`.

### 7.4 Restart and shutdown

- expired `PREPARING` يمكن إرجاعها إلى `PENDING` مع إبطال الملكية القديمة؛ لا SMTP سبقتها.
- expired `SENDING` تصبح `UNKNOWN`، وليس `PENDING`.
- graceful shutdown توقف claims الجديدة وتعالج interruption؛ لا تعتبر interrupt دليل عدم قبول SMTP.
- DB fencing لا تلغي network request أُرسلت فعلًا. عامل قديم قد ينهي SMTP بعد فقدان الملكية؛ لذلك لا تعيد instance أخرى إرسال `UNKNOWN` تلقائيًا.

### 7.5 Email guarantees and tradeoff

نضمن durable event deduplication وintent persistence؛ لا نضمن exactly-once email delivery. `Message-ID` ثابتة للتتبع وليست idempotency guarantee من SMTP.

السياسة المحافظة تقلل automatic duplicate emails، لكنها قد تترك رسالة لم تُرسل أصلًا في `UNKNOWN`، مثل crash بعد `SENDING` COMMIT وقبل الاتصال. الإعادة التلقائية ستحسن الوصول في هذه النافذة لكنها قد ترسل نسخة ثانية عندما كان المزود قد قبل الرسالة. نختار manual review بدل إخفاء هذا التوازن.

راجع [SMTP acceptance and timeouts, RFC 5321](https://www.rfc-editor.org/rfc/rfc5321.html)، خصوصًا §4.2.5 و§4.5.3.2.6.

<a id="s08"></a>
## 8. Minimal Manual UNKNOWN Review / Recovery Runbook

هذا إجراء تشغيلي موثق، دون admin UI أو reconciliation worker جديدة. التنفيذ لاحقًا يوفّر SQL/runbook محددة ومراجعة للحالات المقصودة، مع audit fields في نفس notification row.

1. **Stabilize:** أوقف delivery execution في كل instances التي قد تملك المحاولة، وانتظر انتهاء/إنهاء العمليات القديمة وnetwork timeouts. انتهاء lease وحده لا يثبت توقف SMTP القديمة.
2. **Identify:** حدّد `notification_id`, `event_id`, destination، stable `message_id`، وقت المحاولة وآخر token. افحص الحالة الملتزمة قبل اتخاذ أي إجراء.
3. **Inspect:** محليًا ابحث في Mailpit باستخدام Message-ID ووقت/مستلم الرسالة. عند مزود Phase 7 بعد اعتمادها استخدم أدلة القبول المتاحة. عدم وجود الرسالة في صندوق تمت تصفيته أو حذفه ليس إثباتًا أنها لم تُقبل.
4. **Proven accepted:** تحديث مشروط من `UNKNOWN` إلى `SENT` مع `reviewed_by`, `reviewed_at`, reason/evidence reference؛ لا إرسال.
5. **Proven not accepted:** manual requeue مشروطة إلى `PENDING` بعد إبطال الملكية القديمة، مع حفظ الهوية والمحتوى وMessage-ID الأصلية وتسجيل السبب.
6. **Still uncertain:** تبقى `UNKNOWN`، أو يقرر المشغل suppression إلى `SKIPPED`. إعادة الإرسال رغم الغموض تحتاج قرارًا يدويًا صريحًا يسجل قبول احتمال duplicate؛ ليست automatic recovery.
7. **Resume and verify:** فعّل worker مجددًا وافحص committed state والـmailbox. لا تعدّل inbox أو Kafka offsets كي تعيد إرسال Email واحدة.

الـmanual update تعتمد expected current state؛ إذا لم تتطابق لا تتجاوزها forcefully. تصحيح contact أو authorization failure قبل SMTP يسمح بإعادة تجهيز موثقة، دون تغيير الحقيقة الأصلية للحدث.

<a id="s09"></a>
## 9. Startup, Consumer Offsets and Historical Events

### 9.1 Local startup decision

- Consumer group ثابتة محليًا: `notification-service-local-v1`، مشتركة بين instances المحلية.
- `auto.offset.reset=earliest`؛ تنطبق عندما لا توجد committed offset صالحة، ولا تعيد التشغيل من البداية كل مرة.
- عند restart نكمل committed offsets؛ لا random group IDs ولا reset تلقائي في startup script.
- استهلاك backlog محليًا مقصود ومسموح لأنه يذهب إلى Mailpit فقط.
- consumer وdelivery لهما enable flags مستقلة، disabled by default. يمكن حفظ intents دون بدء الإرسال.

اختيار `latest` وحده ليس historical-email safety gate، ولا يغيّر offsets الموجودة. راجع [Kafka consumer configuration](https://kafka.apache.org/42/configuration/consumer-configs/).

### 9.2 Destination binding

كل intent تحفظ `destination_id` ثابتة مثل `local-mailpit`. Worker لا claim إلا rows لنفس destination المُعدة. لا relabel ولا promotion تلقائية لطلبات Mailpit عند تغيير SMTP host أو credentials.

الإعداد المحلي يتحقق من mode وMailpit host/port المعتمدة؛ mismatch تفشل بدء delivery بدل إرسالها بالوجهة الخطأ. Mailpit forwarding وrelaying تبقيان disabled؛ Phase 7 تستخدم اتصالًا مباشرًا بالمزود الحقيقي، لا Mailpit relay. secrets لا تدخل Kafka أو repository أو notification content. guards الحالية تبقى كما هي حتى تنفيذ المرحلة النهائية المصرح به.

### 9.3 Phase 7 — Implemented safety controls; live-provider verification pending

The safety rules below are implemented in this round; see section 21 for exact configuration and verification. Original live-Gmail acceptance requirements remain a future explicitly authorized operation. `sender-verified` is an operator attestation, not automatic provider/DNS verification.

Real SMTP Integration أصبحت **آخر مرحلة تنفيذية في Sprint 7**. التنفيذ الحالي ما زال يرفض real/external SMTP، ولم تُضف credentials أو TLS/provider configuration أو إرسال حقيقي في هذا التحديث. الدخول للمرحلة يتطلب نجاح Phase 5 Mailpit E2E وPhase 6 review gate وموافقة المستخدم الصريحة. معايير القبول التفصيلية في section 12.

#### Activation and historical-event safety

1. delivery تبقى disabled افتراضيًا. لا يكفي تغيير host/port لتفعيل real sending؛ يلزم real-send opt-in صريح بعد الاعتماد.
2. استخدام Notification DB/environment معزولة للـcontrolled provider tests وconsumer group ثابتة خاصة بها، مثل `notification-service-real-smtp-test-v1`؛ لا reuse أو copy لقاعدة Mailpit، ولا touch لقاعدة Windows Payment.
3. destination ID جديدة صريحة للمزود/البيئة، مثل `real-smtp-controlled-v1`. تبقى `local-mailpit` intents مرتبطة بوجهتها الأصلية؛ لا إعادة تسمية أو promotion أو إعادة claim لها لدى المزود الحقيقي.
4. `email-not-before` ثابتة ومعتمدة بـUTC، لا `now()` متغيرة عند كل restart. real delivery ترفض التفعيل عند نقصها أو نقص allowlist/auth/TLS/sender settings المطلوبة. أي توسيع للنافذة يحتاج مراجعة صريحة؛ لا backfill تلقائي.
5. Kafka ingestion وحدود ACK تبقيان كما هما: inbox + intent commit ثم ACK. عند غياب offset نبدأ من `earliest`؛ لا نستخدم offset reset أو `latest` كبديل لحماية الإرسال. policy قبل SMTP تفحص `consumed_events.occurred_at` المحفوظة، وتضع intent التاريخية في `SKIPPED / HISTORICAL_EVENT` بمعاملة قصيرة قبل أي send. يظل الحدث وقرار عدم الإرسال محفوظين، دون إعادة كتابة consumer.
6. إعادة فحص destination/cutoff/recipient allowlist قبل committed `SENDING` boundary. `occurredAt < email-not-before` مستبعدة ولو وصلت متأخرة أو حاولنا retry بعد restart. لا نعتمد على arrival time لإثبات حداثة الحدث.
7. عنوان Gmail واحد محدد يوافق عليه المستخدم ويملك حق استخدامه، لا wildcard أو سماح لكل `gmail.com`. المستلم المحفوظ نفسه لازم يطابق allowlist؛ لا redirect إلى Gmail عبر استبدال recipient snapshot. غير المطابق يُستبعد بسبب موثق، مثل `RECIPIENT_NOT_ALLOWLISTED`، قبل SMTP.
8. credentials من environment/secrets فقط. توثيق host/port وverified From/reply-to عند استعمالها، SMTP authentication، وTLS required: STARTTLS المطلوبة أو implicit TLS حسب المزود، مع certificate/hostname verification ودون trust-all أو plaintext fallback.
9. استخدام نفس SMTP sender/worker وحدود المعاملات و`PREPARING/SENDING/UNKNOWN` وMessage-ID؛ تتغير configuration وضوابط الأهلية فقط. نتيجة acceptance الغامضة تظل UNKNOWN، ولا تتحول إلى resend تلقائية لمجرد أن المزود حقيقي.
10. preview للتعداد/الوجهة/cutoff والعينة، ثم عدد اختبارات محدود وموافق عليه، ثم إعادة real sending إلى disabled. لا batch عامة لكل المستخدمين ولا إعادة إحياء SKIPPED أو UNKNOWN على restart.

هذه السياسة تستبعد delayed historical facts أيضًا؛ قد يؤخر أو يمنع ذلك إشعارًا قديمًا مقصودًا، وهو tradeoff معلن لمنع accidental historical emails. لا تغيير خفي للـcutoff لإرسال backlog. المتطلبات لا تحتاج activation framework أو deployment platform جديدة.

#### Sender/domain readiness and provider acceptance

- اختيار مزود SMTP واحد وsender/domain واحدة قبل المرحلة، اعتمادًا على حساب المستخدم وإمكانات التحقق المتاحة؛ لا اختيار vendor أو DNS modification في جولة التوثيق الحالية.
- إتمام sender identity/domain verification التي يطلبها المزود. توثيق SPF وDKIM وDMARC/alignment للـsending domain حيث تنطبق، وما تديره الجهة المزودة وما يحتاج صلاحية DNS من المستخدم. التحقق من configured/effective results عند توفرها؛ لا ادعاء أن Gmail reception أو SMTP ACK وحدهما يثبتان جميع DNS checks.
- إثبات confirmed provider acceptance مع committed `SENT`، وحفظ evidence آمنة مثل timestamp وMessage-ID/provider reference إن أتاحتها الخدمة؛ لا log للـcredentials أو bodies أو Gmail address كاملة.
- فحص وصول controlled email إلى Gmail وheaders عند إمكان ذلك كدليل إضافي. يبقى `SENT` معناه SMTP acceptance، لا وعدًا دائمًا بوصول inbox أو تجاوز spam filtering.
- اختبارات الأعطال الآلية تستخدم SMTP fixture مضبوطة للأخطاء وTLS/auth failures وambiguous replies؛ لا نسبب provider outage أو محاولات credentials خاطئة متكررة على الحساب الحقيقي.
- في الجولة الحالية live-provider verification ممنوعة صراحةً. لذلك نفصل نجاح implementation/isolated tests عن readiness لدى مزوّد حقيقي، ولا نعلن إغلاق Sprint 7 تلقائيًا.

Kafka retention تحد ما يمكن استرجاعه؛ `earliest` لا تستعيد records حُذفت أصلًا. فقد Notification DB مع بقاء offsets يحتاج runbook restore/replay منفصلة؛ لا نبدأ بقاعدة فارغة ونتجاهل هذه الفجوة.

<a id="s10"></a>
## 10. Event Contracts and Email Content

نستهلك الـenvelope الحالية: `eventId`, `eventType`, `schemaVersion`, `producer`, `aggregateType`, `aggregateId`, `occurredAt`, `payload` كـobject. نحافظ على هوية الحدث ووقته وpayload المحفوظة أثناء retries.

| Topic / key | Event | Payload fields الموجودة | Content decision |
|---|---|---|---|
| `booking.events.v1` / `bookingId` | `BookingConfirmed` | `bookingId`, `userId`, `paymentId`, `confirmedAt` | تأكيد أن Booking تأكدت، مع مرجعها ووقت التأكيد |
| `booking.events.v1` / `bookingId` | `BookingExpired` | `bookingId`, `userId`, `expiresAt` | انتهاء مهلة Booking؛ لا ادعاء أن الدفع فشل أو لم يحصل |
| `booking.events.v1` / `bookingId` | `BookingCancelled` | `bookingId`, `userId` | إلغاء Booking؛ لا نختلق `cancelledAt` داخل payload؛ يمكن عرض envelope `occurredAt` كوقت الحدث |
| `payment.events.v1` / `paymentId` | `PaymentSucceeded` | `paymentId`, `bookingId`, `userId`, `amount`, `currency`, `succeededAt` | نجاح الدفع، مع الفصل الصريح عن تأكيد الحجز |
| `payment.events.v1` / `paymentId` | `PaymentRefunded` | `paymentId`, `bookingId`, `userId`, `providerRefundId`, `refundedAt` | نجاح technical refund الموثق؛ لا مبلغ/عملة غير موجودين في هذا العقد |

### PaymentSucceeded wording

> **Subject:** تم تأكيد عملية الدفع — Payment received
>
> تم تأكيد نجاح الدفع بقيمة `{amount} {currency}` للحجز `{bookingId}`، بمرجع دفع `{paymentId}`. نجاح الدفع وحده لا يؤكد الحجز؛ إشعار تأكيد الحجز منفصل ويصدر عند وصول `BookingConfirmed`.

نعرض وقت الحدث بوضوح، خصوصًا عند التأخير. لا نفترض أن هذه الرسالة وصلت قبل أو بعد refund notice. `PaymentSucceeded` و`PaymentRefunded` تصفان حقيقتين ماليتين وليستا آخر booking status.

القوالب الأولى بسيطة وقابلة للاختبار، مع HTML escaping وtext alternative إذا استُخدم HTML. لا أسماء مسافرين أو أرقام رحلات أو مبلغ refund من التخمين. لا API enrichment إضافية إلى Booking/Flight ضمن هذه الخطة.

### Cross-topic ordering

Booking وPayment topics مستقلتان ومفاتيحهما مختلفة. لا ننتظر `PaymentSucceeded` لقبول `BookingConfirmed` ولا نرفض refund notice لأن receipt لم تصل بعد. لا نعد بترتيب وصول البريد؛ إرسال SMTP وتوزيعها خارج ترتيب Kafka. لا نضيف financial projection أو correlation engine لهذه المرحلة.

<a id="s11"></a>
## 11. Concurrency and Failure Matrix

| Trigger / failure | Durable result | Offset / delivery behavior | Recovery |
|---|---|---|---|
| Same valid event on another offset | one inbox + one intent | ACK after committed dedup check | no second intent |
| Two consumers race for same event | DB uniqueness wins | loser confirms committed matching event | no duplicate intent |
| Same ID, altered content | original unchanged + quarantine | ACK only after quarantine commit | operator inspects conflict |
| Invalid JSON / UTF-8 / tombstone | quarantine raw record | ACK after quarantine commit | inspect; no silent ignore |
| Invalid-record replay | same quarantine row | no duplicate row; ACK after committed check | unique topic/partition/offset |
| DB failure before/at ingest COMMIT | rollback or unknown commit outcome | no ACK; retry | replay checks committed state |
| DB COMMIT then offset commit failure | inbox/intent remain durable | possible replay | dedup prevents second intent |
| Quarantine DB unavailable | no durable rejection yet | no ACK / no recovered-success | retry, visible outage |
| Auth timeout/5xx/429 | intent retained and deferred | no SMTP yet | durable backoff |
| Auth 401/403 | FAILED with safe config error | no customer/admin fallback | fix config; manual requeue |
| Missing/ineligible user | FAILED or SKIPPED per policy | no SMTP | inspect source data/policy |
| Two workers claim same intent | one active owner | only winner can prepare/send | SKIP LOCKED + fencing |
| Expired PREPARING | PENDING with invalidated old owner, or FAILED at retry exhaustion | safe recovery, saved snapshot retained | old worker cannot win SENDING CAS |
| Ambiguous SENDING COMMIT | maybe SENDING persisted | caller does not send | conservative lease recovery / review |
| Confirmed transient SMTP rejection | PENDING with backoff, or FAILED at retry exhaustion | same identity/content on retry | bounded delays; default five claimed attempts |
| Confirmed permanent SMTP rejection | FAILED | no automatic resend | fix recipient/provider issue |
| Timeout after possible SMTP acceptance | UNKNOWN | never automatic resend | manual review |
| SMTP ACK then DB failure | SENT if commit succeeded, else unresolved SENDING | no immediate SMTP retry | record same outcome or UNKNOWN |
| Crash after SENDING, before SMTP | eventually UNKNOWN | conservative, possibly unsent | manual review; acknowledged tradeoff |
| Old worker returns after lease recovery | cannot overwrite through old token | network effect may already exist | no new automatic send |
| Old manual review after a newer UNKNOWN attempt | conditional SQL affects zero rows | no state/content/audit overwrite | fresh evidence + exact reviewed updated_at required |
| Manual review while status remains SENDING | conditional SQL affects zero rows | active lockToken/state unchanged | stop all workers and wait for network completion before reviewing UNKNOWN |
| Auth/Mailpit availability lost after ingestion | original inbox/intent remain | consumer offset remains committed independently of SMTP | resolve delivery state only; do not replay financial operations |
| Notification DB failure after source publisher ACK | source outbox remains PUBLISHED; consumer offset is not advanced | durable Kafka record awaits Notification recovery | no Booking/Payment business-state mutation |
| Kafka unavailable | no new ingestion | existing committed intents can continue | broker recovery resumes consumer |
| SMTP unavailable | intents accumulate/defer | Kafka ingestion can continue | retry only safe outcomes |
| REAL_SMTP with missing opt-in/credentials/sender/allowlist/TLS/cutoff | startup rejected before consumer/delivery starts | no SMTP | correct configuration; live use still needs approval |
| Existing local-mailpit intent with REAL_SMTP configured | original destination unchanged | no real claim/send | never promote or rewrite intents |
| Historical/unverifiable event time | SKIPPED with safe reason before contact/SMTP | exact original semantic-envelope time, not arrival time or rounded DB timestamp | no startup reactivation |
| Non-allowlisted original/snapshot recipient | SKIPPED before SENDING | no recipient replacement or SMTP | explicit policy review; immutable snapshot retained |
| Same real destination with changed endpoint/TLS/sender/cutoff | startup rejected by immutable binding check | no consumer/delivery startup | new explicitly approved destination; no queue promotion |
| TLS absent, untrusted certificate or wrong hostname | no SMTP AUTH/DATA acceptance | known-unsent connection failure may retry to cap | fix provider/trust configuration; never disable verification |

<a id="s12"></a>
## 12. Implementation Phases and Concrete Acceptance Criteria

كل مرحلة تنتهي بإثبات ضماناتها. **Phases 1–6 completed. Current scope is Phase 7 implementation + isolated verification only; see section 21.** live-provider approval/acceptance لم تُنفّذا، ولا يغلق Sprint 7 تلقائيًا.

### Phase 0 — Lock contracts and operational decisions

**Work:** اعتماد هذا المرجع، الأحداث الخمسة، active-user eligibility، Auth branch، raw-byte ingestion، quarantine uniqueness، conservative UNKNOWN، وhistorical-email guards.

**Acceptance:**

- القرارات الستة المطلوبة من review موثقة دون defaults غير محسومة.
- فصل approved plan عن implemented behavior واضح.
- لا customer/financial contract جديد مطلوب لتنفيذ النطاق.
- أي تغيير لاحق في ambiguity أو historical cutoff يُراجع صراحة.

### Phase 1 — Notification foundation and local infrastructure

**Work:** module، dependencies المتوافقة، config validation، Flyway V1، PostgreSQL جديدة، Mailpit وإعدادات opt-in.

**Acceptance:**

- module تدخل Maven reactor؛ build تنجح.
- fresh PostgreSQL تنفذ migration وتثبت PK/FK/CHECK/unique constraints والفهارس.
- consumer/delivery disabled by default؛ startup لا يتطلب Auth/SMTP/Kafka متاحة عند تعطيل المسارات المعتمدة عليها.
- تفعيل مسار بإعدادات ناقصة يفشل برسالة آمنة واضحة.
- compose additions لا تغير existing databases/volumes أو applied migrations؛ Mailpit محلية دون relay.

### Phase 2 — Durable Kafka ingestion and quarantine

**Status: IMPLEMENTED / VERIFIED / APPROVED.** Historical execution evidence is in section 19; current regression supersedes those counts in section 20.

**Work:** raw listener، validation، atomic inbox + intent، durable quarantine، exact error handler وACK policy.

**Acceptance:**

- valid fixtures للأحداث الخمسة تنشئ committed inbox وintent واحدة لكل event.
- malformed JSON وinvalid UTF-8 وnull value وinvalid key تُحفظ فعليًا قبل offset commit.
- replay لنفس invalid topic/partition/offset لا يضيف quarantine row أخرى، بما يشمل concurrent processing.
- inbox failure وintent failure وquarantine failure وCOMMIT failure لا تؤدي إلى ACK أو default skip، حتى بعد تكرارات تتجاوز threshold الافتراضية.
- COMMIT-before-ACK crash وrebalance/restart تعيدان السجل دون intent ثانية.
- same-ID content conflict تحفظ للمراجعة دون تغيير النسخة الأصلية.

### Phase 3 — Minimal Auth contact and accurate templates

**Work:** endpoint داخلية، narrow SERVICE authentication branch، client outcomes، خمسة قوالب.

**Acceptance:**

- valid notification SERVICE token تنجح؛ user token، wrong service، wrong type/role، bad signature وexpired/missing-exp token تُرفض بالـHTTP الفعلية.
- CUSTOMER login/profile وuser JWT الموجودة تستمر بالعمل، وSERVICE token لا تدخل customer/admin routes.
- missing user، inactive user، invalid email، 401/403، 429 و5xx/timeouts تتبع جدول outcomes؛ لا SMTP side effect أثناء فشل contact.
- PaymentSucceeded wording تفرق صراحة بين payment success وbooking confirmation.
- لا template تعتمد على field غائبة أو تعرض HTML غير escaped.

### Phase 4 — Safe email delivery worker and scheduling

**Work:** PREPARING claim، durable SENDING boundary، SMTP adapter، result fencing، backoff، shutdown/recovery، scheduler opt-in وmanual audit fields.

**Acceptance:**

- actual Mailpit تستقبل رسالة بالقالب والمستلم وMessage-ID المتوقعين؛ DB تصبح SENT بعد confirmed acceptance.
- HTTP وSMTP تعملان دون active DB transaction؛ claim وSENDING commit مثبتتان قبل كل boundary.
- workerان لا يملكان نفس intent فعليًا؛ lost ownership تمنع SENDING transition/result overwrite.
- expired PREPARING تستعاد بأمان، وexpired SENDING تصبح UNKNOWN فقط.
- ambiguous timeout وACK-followed-by-DB-failure لا ينشئان immediate resend.
- interruption وshutdown لا تحولان uncertain outcome إلى safe retry.
- scheduler لا تتداخل داخل instance؛ lease/timeout budget validated؛ network calls bounded.

### Phase 5 — End-to-end, replay and operator recovery

**Status: IMPLEMENTED / VERIFIED — pending user review.** Fifteen actual publisher-to-Mailpit boundary cases; see section 20 for scope and evidence.

**Work:** source publishers الفعلية → Kafka → Notification DB → Mailpit، وتطبيق failure/recovery scenarios.

**Acceptance:**

- عقود الأحداث الخمسة تصل عبر Kafka حقيقية، لا مباشرة عبر mocked listener.
- producer redelivery بنفس eventId لا تنتج intent إضافية؛ stable template/recipient/Message-ID عبر safe retries.
- Kafka outage/recovery وAuth/SMTP failures تترك work دائمة دون تغيير Booking/Payment.
- SMTP test endpoint تقبل الرسالة ثم تقطع الرد لإثبات UNKNOWN بوضوح.
- runbook UNKNOWN تختبر accepted evidence، confirmed unsent، unresolved، وexplicit manual retry؛ audit fields محفوظة.
- immutable destination واختبارات رفض real/external SMTP قبل Phase 7 تمنع Mailpit backlog من real-target delivery. تُعرض نتائج Mailpit E2E للمستخدم؛ نجاحها لا يفعّل real sending تلقائيًا.

### Phase 6 — Pre-provider regression, Mailpit review gate and documentation

**Status: IMPLEMENTED / VERIFIED — pending user review.** Four clean Maven verification suites passed; one pre-existing disabled Payment smoke test is explicitly reported in section 20.

**Work:** complete pre-provider Maven verify، review security/transactions/duplication، توثيق نتائج Mailpit E2E والتشغيل والأدلة، ثم مراجعتها مع المستخدم قبل المرحلة النهائية. هذا gate لاعتماد أساس Notification، وليس إغلاق Sprint 7 بالكامل.

**Acceptance:**

- Notification، Booking، Payment، وAuth regression عندما تتغير تنجح؛ Surefire/Failsafe counts وskips تُذكر منفصلة.
- التقارير تؤكد تنفيذ integration tests فعلًا؛ لا استنتاج من اسم `verify` فقط.
- Docker blocker أو test failure معلن؛ لا إغلاق للمرحلة مع required tests غير منفذة.
- final diff محصور بالنطاق؛ لا applied migration changes، secret values، business-rule changes أو dependencies غير لازمة.
- docs تذكر guarantees وUNKNOWN/retention/ordering gaps، دون exactly-once claim.
- نتائج Phase 5 Mailpit E2E والـregression معروضة ومقبولة؛ يلزم **explicit user approval** لبدء Phase 7، وليس استنتاج الموافقة من مجرد نجاح الاختبارات.
- لا commit/push إلا بتعليمات المستخدم.

### Phase 7 — Real SMTP Integration — implementation / isolated verification; live check NOT RUN

**Current authorization supersedes the original live-test part of the plan:** implement the configurable sender and guards, but send no real email and use no real credentials. Section 21 distinguishes completed automated evidence from the still-open live-provider gate. The original acceptance checklist below remains the checklist for that future approved operation.

**Entry gate:** Phase 5 Mailpit E2E تمر، Phase 6 review/regression gate مقبولة، والمستخدم يصرّح ببدء المرحلة. لا يتضمن طلب تحديث هذا المرجع أي تصريح بذلك.

**Work:** ربط provider SMTP حقيقي واحد عبر configuration داخل Notification Service نفسها، واختبارات إرسال محدودة إلى Gmail allowlisted، مع تفعيل صريح وsender/TLS/auth readiness وحماية التاريخ والوجهة. نعيد استخدام Kafka Consumer والـSMTP worker والـstate machine؛ لا separate microservice أو generic provider framework أو admin dashboard أو full bounce subsystem.

**Acceptance criteria:**

1. **Existing reliability preserved:** consumer persistence/ACK logic وevent contracts وstate machine بلا إعادة تصميم؛ network تبقى خارج DB transactions، وsafe retries تعيد استخدام immutable recipient/content/template/Message-ID وdestination.
2. **Disabled by default:** real SMTP لا تعمل ببدء الخدمة أو بتغيير host فقط؛ explicit opt-in مطلوبة. إعداد ناقص أو غير متسق يوقف real delivery قبل network. Mailpit mode تبقى متاحة ومحلية بلا relay.
3. **One approved recipient:** Gmail address محددة وموافق عليها، مع exact allowlist enforcement قبل كل real send، ودون wildcard أو hidden extra recipients أو rewriting لسجل recipient. نجحت negative tests لمستلم غير مسموح.
4. **Secrets and transport:** environment/secrets موثقة؛ لا credentials في Git أو JAR أو logs. authenticated SMTP وTLS required مع التحقق من هوية الخادم؛ TLS/auth errors واضحة وآمنة ولا تسمح plaintext fallback.
5. **Sender/domain verified:** أدلة تحقق identity المطلوبة من المزود، وSPF/DKIM/DMARC configuration/alignment حيث تنطبق موثقة مع limitations وصلاحيات DNS اللازمة. لا ندّعي اكتمال ما لم يتحقق فعليًا.
6. **No historical promotion:** real destination/environment معزولة عن Mailpit؛ اختبارات old Mailpit pending rows، وolder occurredAt، وdelayed replay وrestart تثبت عدم إرسالها إلى real recipients. cutoff UTC ثابتة ومطلوبة، وSKIPPED قرارات دائمة لا يعيد startup تفعيلها.
7. **Real provider evidence:** controlled email واحدة على الأقل إلى Gmail المسموح بها تحصل على confirmed provider acceptance، مع committed SENT وcorrelated evidence؛ وصول الرسالة ومراجعة headers يُوثقان عند توفرهما. لا تُستبدل هذه الخطوة باختبار Mailpit أو mock.
8. **Meaningful failure coverage:** automated tests للأخطاء المؤكدة المؤقتة/الدائمة وauth/TLS/config failures، وambiguous timeout، وACK-followed-by-DB-failure. UNKNOWN لا تُعاد تلقائيًا، ولا توجد immediate blind resend أو تسريب أسرار. لا يلزم إحداث أعطال متعمدة بالحساب الحقيقي لإثبات حالات الشبكة الآلية.
9. **Operational handoff:** توثيق provider settings وverified From، secret injection، allowlist/cutoff/destination، test-email budget، enable/disable/rollback، safe UNKNOWN review، quotas/rate limits والـspam/bounce limitations. rollback تعطل real delivery وتحافظ على queues/identities؛ لا تحويل real uncertain work إلى Mailpit أو provider أخرى.
10. **Final regression and review:** Maven verify للخدمات المتأثرة والـBooking/Payment regression المطلوبة تنجح مع counts وskips وIT execution evidence فعلية؛ final diff/security review والتوثيق يتضمنان المرحلة النهائية. أي real-provider verification blocker يبقى معلنًا، ولا نغلق Sprint 7 على أساس Mailpit وحدها.

**Inputs needed before implementation, not blockers for this documentation update:** provider account، SMTP endpoint/auth credentials، sender identity/domain وDNS access إن لزمت، Gmail address المملوكة/المصرح بها، cutoff ثابتة، وميزانية إرسال اختبارات محددة. لا أسرار أو عنوان شخصي فعلي في هذا الملف. نطلب الناقص عندما تُعتمد المرحلة، ولا نبدأها الآن.

<a id="s13"></a>
## 13. Meaningful Test Plan | كيف نثبت الضمانات؟

### 13.1 Infrastructure

- real PostgreSQL وKafka Testcontainers، وMailpit container pinned لنسخة معتمدة أثناء التنفيذ.
- disposable Auth data للـcontact HTTP/security tests؛ لا تعديل حسابات أو قواعد حالية.
- fake SMTP endpoint مضبوطة لاختبار loss of final reply/definitive rejection؛ Mailpit وحدها happy path لا تكفي لإثبات ambiguity.
- latches/barriers وbounded polling/Awaitility؛ لا sleeps تعتمد عليها صحة السباق.
- integration tests تقرأ committed DB state من اتصال/transaction منفصلة، وتفحص broker committed offsets الفعلية.

### 13.2 Proposed test groups

| Test group | Evidence المطلوبة |
|---|---|
| Schema migration IT | fresh DB، constraints، due/lease indexes، quarantine uniqueness |
| Ingestion IT | all contracts، actual offsets، DB rollback/commit failures، malformed bytes، repeated invalid record |
| Consumer concurrency/restart IT | duplicate identity across offsets، two consumers، commit-before-ACK، rebalance |
| Auth contact HTTP tests | signature/claims/authorization، CUSTOMER regression، every contact outcome |
| Template unit tests | exact supported fields، safe wording، HTML escaping، UTC event time |
| Delivery store IT | SKIP LOCKED، per-claim token، expired PREPARING/SENDING، fenced updates |
| Delivery unit tests | call ordering، classification، no active TX، ACK/DB failures، interruption |
| SMTP IT | real Mailpit content، stable Message-ID، definitive refusal، accepted-but-reply-lost ambiguity |
| Scheduling/configuration tests | disabled defaults، no overlap، timeout budgets؛ Phases 1–6 Mailpit guards؛ Phase 7 opt-in/auth/TLS/allowlist/destination/cutoff guards |
| End-to-end IT | actual source store/worker → Kafka → inbox/intent → Mailpit؛ no Stripe calls needed for email plumbing |
| Phase 7 SMTP implementation | automated PostgreSQL/Kafka/loopback TLS/AUTH tests; real Gmail/provider acceptance remains NOT RUN / separately authorized |
| Regression | Booking/Payment existing business and atomicity suites؛ Auth existing CUSTOMER paths |

لا نحتاج Stripe حقيقية أو business mutations على Windows DB لاختبار هذا المسار. source publisher tests يمكنها استخدام durable event fixtures في قواعد معزولة؛ existing financial tests تبقى إثبات الحقيقة المالية نفسها.

Live provider tests في Phase 7 disabled by default ولها recipient/budget/credentials وموافقة صريحة؛ automated failure tests تعمل بfixtures معزولة دون real emails. absence of credentials أو skipped live check لا يثبت نجاح المرحلة النهائية ولا يسمح بإغلاق Sprint 7. نذكر نتائج Maven والـlive acceptance evidence منفصلة، دون عد رسائل Gmail المرسلة كاختبارات نجحت ما لم يوجد execution proof.

### 13.3 Planned verification commands

الأوامر التالية من repository root باستخدام Maven المثبتة؛ لا root Maven wrapper في المصدر الحالي. Phase 1 تشغّل Notification فقط. Regression للخدمات الأخرى مطلوب عند مراحلها المعنية أو final closure، ولا ندّعي تنفيذه في Phase 1:

```powershell
mvn -pl services/notification-service -am verify
mvn -pl services/auth-service -am verify
mvn -pl services/booking-service -am verify
mvn -pl services/payment-service -am verify
```

نتأكد أن Surefire وFailsafe configured فعلًا للـmodule الجديدة، ثم نفحص `target/surefire-reports` و`target/failsafe-reports`. runtime dependencies للـreactor لا تبرر تجاهل service tests. الاختبارات السابقة ليست evidence لاختبارات Sprint 7 الجديدة.

<a id="s14"></a>
## 14. Implemented File Map | خريطة الكود الفعلية

**Project convention:** application services لها interface في `service/` وimplementation في `service/impl/`. Workers, JDBC stores, SMTP adapters and configuration remain focused components; no unnecessary interface layers. The approved package organization groups delivery models, persistence and SMTP by responsibility.

| Area | Actual source / responsibility |
|---|---|
| Module | `services/notification-service/pom.xml`, `NotificationServiceApplication.java` |
| Kafka | implemented `consumer/NotificationEventListener.java`, `NotificationEventValidator.java`, `config/NotificationKafkaConfiguration.java` |
| Ingestion | `service/NotificationIngestionService.java` interface، و`service/impl/NotificationIngestionServiceImpl.java` تطبق REQUIRES_NEW / READ_COMMITTED transaction boundary مع JDBC operations؛ لا repository layer إضافية |
| Persistence | JDBC inbox/quarantine/delivery operations؛ grouping مناسب دون generic framework |
| Delivery | `delivery/NotificationDeliveryWorker.java`, `NotificationDeliveryJob.java`; `delivery/model/{DeliveryClaim,PreparedEmail,SmtpResult}.java`; `delivery/store/JdbcNotificationDeliveryStore.java`; `delivery/smtp/SmtpEmailSender.java` |
| Contact | `service/NotificationContactService.java`, `service/impl/NotificationContactServiceImpl.java`, `contact/ContactResolution.java` |
| Templates | `service/NotificationTemplateService.java`, `service/impl/NotificationTemplateServiceImpl.java`, `template/RenderedEmail.java`; pure text/escaped HTML, no resource templates required |
| Configuration | `application.properties` وvalidated consumer/delivery properties؛ placeholders دون secrets |
| Schema | V1 foundation + V2 semantic envelope unchanged; additive Phase 7 V3 real-destination binding, see section 21 |
| Tests | unit + `*IT` للمجموعات المذكورة أعلاه |
| Aggregation | إضافة module في `services/pom.xml` |
| Auth | `InternalUserContactController.java`, response DTO، narrow changes في `JwtProvider`, `JwtTokenValidator`, `SecurityConfig`، واختباراتها |
| Infrastructure | `infra/dev/compose.yml`, secrets initializer عند الحاجة، `.env.example`, README؛ additions فقط |
| Phase 7 | `NotificationSmtpProperties`, `NotificationDeliveryPolicy`, `NotificationDestinationConfiguration`, V3 destination binding, shared `SmtpEmailSender`, controlled TLS tests; no consumer/state-machine redesign |
| Documentation | تحديث هذا المرجع بأدلة التنفيذ والتشغيل؛ لا إنشاء competing Sprint 7 plans |

لا نعدل Booking/Payment source أو contracts لهذا النطاق. وجود regression tests لهما لا يعني فتح business refactor. نضيف port فقط إذا احتاجت الخدمة HTTP health/management؛ `7175` وNotification DB host port `15436` مقترحان ويُتحقق من عدم تعارضهما أثناء التنفيذ.

<a id="s15"></a>
## 15. Local Operations and Observability

### 15.1 Proposed local endpoints

| Component | Local proposal |
|---|---|
| Existing Kafka host listener | `localhost:19092`، موجودة في infra الحالية |
| Notification PostgreSQL | new isolated `notification_db` على `127.0.0.1:15436` |
| Mailpit SMTP | `127.0.0.1:1025` من IntelliJ؛ `mailpit:1025` بين containers |
| Mailpit UI | `http://127.0.0.1:8025` |

أضيفت Notification/Mailpit definitions في Phase 1 تحت profile `notifications`. اختبارات PostgreSQL وMailpit تستخدم containers disposable على random ports؛ الـcompose development services ليست شرطًا للاختبارات. ports المنشورة على localhost، مع PostgreSQL `17.12-alpine3.23` وMailpit `v1.34.0`. راجع [Mailpit Docker documentation](https://mailpit.axllent.org/docs/install/docker/).

### 15.2 Startup sequence after implementation

1. Start the existing Kafka infrastructure and both topics; no topic reset or consumer-group reset.
2. Start only the separate Notification PostgreSQL and Mailpit services; preserve existing volumes and host PostgreSQL.
3. Configure Notification datasource environment; defaults keep ingestion/contact/delivery disabled.
4. Enable ingestion to inspect committed inbox/PENDING intents independently of Auth/SMTP.
5. Point the contact client at the intended local Auth instance and securely supply its matching SERVICE signing key.
6. Explicitly enable local delivery; inspect Mailpit and persisted SENT results. Runnable PowerShell commands and testing prerequisites are in section 20.

تعليمات البنية القديمة في [infra README](../../infra/dev/README.md) ما زالت صالحة للـinfrastructure؛ أوامر التطبيق الحالية في section 20 هي المرجع. Kafka pause/resume timer وdelivery scheduler منفصلتان؛ SMTP لا تشغل Kafka retry timer.

### 15.3 Minimal operational visibility

- Implemented safe failure diagnostics expose operation/stage, event/notification identifiers, source coordinates and validated SQLSTATE where available. No custom accepted-event metrics or alerting platform is claimed.
- pending count/oldest age، FAILED/UNKNOWN counts، attempt count وexpired leases.
- identifiers الآمنة: eventId، notificationId، Message-ID، source topic/partition/offset، safe error code.
- لا email addresses كاملة أو bodies أو JWT أو raw event content في logs.
- القراءة التشغيلية عبر read-only SQL/runbook أو health/metrics الملائمة؛ لا admin application جديدة.
- alert/log واضح عندما لا تتقدم ingestion بسبب DB أو تبقى UNKNOWN دون مراجعة.

### 15.4 Phase 7 deployment handoff — configuration implemented; live activation still prohibited

بعد تنفيذ واعتماد المرحلة النهائية، توثق نفس الخدمة الإعدادات الفعلية التالية دون secrets في الملف:

| Setting / operation | Required documentation and verification |
|---|---|
| Provider connection | one selected SMTP provider، host/port، SMTP authentication، secret injection وrotation procedure |
| TLS | required transport mode، certificate/hostname checks، failure behavior؛ لا plaintext/trust-all fallback |
| Sender | verified From/domain، reply-to إن استعملت، provider identity requirements وSPF/DKIM/DMARC evidence حيث تنطبق |
| Activation | disabled defaults، explicit real opt-in، exact Gmail allowlist، distinct destination/environment وfixed UTC cutoff |
| Controlled test run | owned/approved Gmail address من private configuration، safe event fixtures، finite approved send count، Message-ID/acceptance evidence |
| Stop / rollback | تعطيل real execution أولًا؛ حفظ pending/UNKNOWN identities وعدم تحويلها إلى Mailpit أو destination جديدة |
| Limits | quotas/rate limits حسب المزود المختار، spam/delivery uncertainty، no full bounce processing، UNKNOWN manual review |

لا host أو credentials أو Gmail address فعلية مضمنة هنا. Mailpit-only guards هي المنفذة حاليًا؛ أوامر تشغيل Phases 1–6 في section 20. تعليمات provider/DNS/real SMTP تبقى متطلبات Phase 7 المخططة، وليست أوامر منفذة أو تصريحًا بإرسال حقيقي.

<a id="s16"></a>
## 16. Completion Criteria and Known Limitations

### Sprint 7 ready to close only when

- كل phase acceptance criterion المطلوبة مثبتة بنتيجة تنفيذ فعلية.
- الخمسة events تعمل في مسار Kafka → PostgreSQL → Mailpit.
- Phase 7 — Real SMTP Integration منفذة ومختبرة بعد approval gate؛ controlled Gmail test تثبت provider acceptance مع durable result، وتوثق sender/TLS/auth readiness.
- duplicate events لا تنشئ duplicate logical notification intents.
- failed persistence لا تُفقد record عبر offset acknowledgement أو recovery افتراضية.
- email network calls خارج DB transactions، مع committed SENDING boundary.
- ambiguity محفوظة ومراجعتها ممكنة؛ لا blind automatic resend.
- disabled defaults وMailpit isolation مختبرة، وreal SMTP opt-in/allowlist/destination/historical cutoff guards منفذة ومثبتة في Phase 7. Mailpit E2E وحدها لا تكفي لإغلاق Sprint 7 كاملًا.
- regression suites تمر وrequired IT تعمل؛ blockers/skips معلنة.
- documentation تطابق source النهائي وحدود الضمان الفعلية.

### Guarantees

- At-least-once Kafka consumption ضمن broker retention وgroup/DB التشغيل الصحيح.
- Durable deduplication للـeventId وواحدة logical Email intent لكل event مدعوم.
- Atomic inbox + intent persistence وquarantine-before-ACK.
- Safe ownership/fencing لتغييرات DB وبدء الإرسال من الحالة المسموحة.
- Known-unsent failures قابلة للإعادة؛ uncertain acceptance لا تُعاد تلقائيًا.

### Known limitations

- لا exactly-once SMTP، ولا ضمان delivered/read أو bounce processing.
- محافظتنا قد تؤخر أو تمنع إشعارًا لم يُرسل عندما لا يمكن إثبات النتيجة؛ manual review مقصودة.
- Message-ID لا تضمن أن provider ستمنع duplicate إذا أعاد المشغل الإرسال.
- لا global ordering بين topics أو ترتيب مضمون لوصول البريد.
- contact الحالية لا تمثل بالضرورة عنوان المستخدم وقت وقوع الحدث.
- لا retention cleanup أو broad reconciliation subsystem في هذه المرحلة؛ DB growth تحتاج متابعة.
- quarantine تحتاج مراجعة؛ تصحيح الحدث وإعادة تشغيله عملية مقصودة، لا silent reinterpretation.
- وجود رسائل قديمة خارج Kafka retention أو فقد deduplication database يحتاج recovery منفصلة.
- Phase 7 توسع التسليم إلى مزود واحد وGmail test allowlisted؛ ليست broad production rollout أو promise بالوصول إلى inbox. تعذر real credentials/verification/acceptance يمنع إغلاق المرحلة النهائية ويُذكر صراحة.
- Windows Payment DB adoption تبقى مهمة منفصلة كما وثقت Sprint 6.

<a id="s17"></a>
## 17. Decision Register and Source References

| ID | Final planning decision |
|---|---|
| D01 | Email only؛ local Mailpit؛ لا in-app/SMS |
| D02 | Consume existing five contracts دون producer/business changes |
| D03 | Raw byte key/value؛ parse داخل التطبيق قبل persistence outcome |
| D04 | ACK بعد committed inbox+intent أو committed quarantine فقط |
| D05 | DB failures retry indefinitely with backoff؛ no successful error-handler recovery |
| D06 | Quarantine unique by topic/partition/offset |
| D07 | Narrow Auth SERVICE branch؛ signed `notification-service` identity؛ CUSTOMER flow preserved |
| D08 | ACTIVE فقط للأحداث الخمسة، بما فيها المالية؛ غير النشط SKIPPED؛ موثق كقرار domain مقصود وحدوده واضحة |
| D09 | PREPARING safely recoverable؛ SENDING uncertainty → UNKNOWN |
| D10 | No automatic resend of UNKNOWN؛ audited manual resolution |
| D11 | Fixed local consumer group + earliest fallback؛ no startup offset reset |
| D12 | LOCAL_MAILPIT default; REAL_SMTP guarded configuration implemented in Phase 7; one exact recipient, auth/TLS, pinned destination/cutoff; live provider verification still requires explicit approval |
| D13 | PaymentSucceeded describes money only؛ BookingConfirmed alone confirms Booking |
| D14 | Proposed new Notification DB only؛ existing Windows payment_db untouched |
| D15 | Phases 1–4 approved; current authorization is Phases 5–6 only; stop for review before Phase 7; no commit/push |
| D16 | Mailpit E2E + Phase 6 approval gate قبل Phase 7؛ real acceptance evidence مطلوبة لإغلاق Sprint 7، لا claim مبني على mock/skip |
| D17 | no separate email microservice/provider framework/dashboard/full bounce subsystem؛ controlled real SMTP stays inside Notification |

### Repository references

- [Sprint 6 Canonical Reference and Handoff](../SPRINT-6/SPRINT6_REFERENCE.md).
- [Services Maven aggregator](../../services/pom.xml).
- [Booking event payloads](../../services/booking-service/src/main/java/com/project/bookingservice/outbox/event/BookingConfirmedPayload.java).
- [PaymentSucceeded payload](../../services/payment-service/src/main/java/com/project/paymentservice/outbox/event/PaymentSucceededPayload.java).
- [PaymentRefunded payload](../../services/payment-service/src/main/java/com/project/paymentservice/outbox/event/PaymentRefundedPayload.java).
- [Auth User](../../services/auth-service/src/main/java/com/project/authservice/entity/User.java), [UserStatus](../../services/auth-service/src/main/java/com/project/authservice/enums/UserStatus.java).
- [Auth JWT provider](../../services/auth-service/src/main/java/com/project/authservice/config/JwtProvider.java), [JWT filter](../../services/auth-service/src/main/java/com/project/authservice/config/JwtTokenValidator.java), [SecurityConfig](../../services/auth-service/src/main/java/com/project/authservice/config/SecurityConfig.java).
- [Existing internal SERVICE token pattern](../../services/payment-service/src/main/java/com/project/paymentservice/security/InternalTokenProvider.java).
- [Development compose](../../infra/dev/compose.yml), [Infrastructure operations](../../infra/dev/README.md).

### External technical references

- [Spring Kafka 4.1 error handling and retry/recovery controls](https://docs.spring.io/spring-kafka/reference/4.1/kafka/annotation-error-handling.html).
- [Kafka 4.2 consumer configuration](https://kafka.apache.org/42/configuration/consumer-configs/).
- [RFC 5321 — SMTP](https://www.rfc-editor.org/rfc/rfc5321.html).
- [Mailpit Docker setup](https://mailpit.axllent.org/docs/install/docker/).

**Original planning evidence:** أول نسخة كانت documentation فقط. تحديث Phase 1 يضيف foundation واختباراتها؛ لا تُنسب نتائجها إلى future consumer/delivery phases. لم تُعدّل existing business databases أو applied Booking/Payment migrations، ولا commit أو push.

<a id="s18"></a>
## 18. Historical Phase 1 Implementation and Verification Evidence

> Historical checkpoint only. Implementation-status statements below describe Phase 1 at that time. Section 20 supersedes them for current scope and test totals.

**Executed 2026-11-28, Asia/Amman. Phase 1 only.**

### 18.1 Implemented behavior

- Notification module مستقلة، executable Spring Boot JAR، وhealth endpoint على loopback.
- Flyway V1 تنشئ `consumed_events`, `email_notifications`, `rejected_messages` في قاعدة Notification جديدة.
- durable identifiers، FK/unique/CHECK constraints، due/expired-lease indexes وUTC-capable columns.
- schema تقبل الاحتفاظ بـprepared recipient/content عند العودة إلى PENDING؛ worker reuse نفسها ما زالت عمل Phase 4، ولا تدّعي هذه الاختبارات تنفيذها.
- config guards تبقي consumer/delivery disabled وترفض تمكينها قبل تنفيذها، وتمنع external/real SMTP destination وunbounded timeouts.
- compose profile `notifications` يضيف NEW PostgreSQL وMailpit؛ لا تعديلات على existing business containers/databases.
- no consumer، ingestion service، Auth change، templates، delivery worker أو scheduler implementation.

### 18.2 Actual results

| Check | Actual result |
|---|---|
| `mvn -pl services/notification-service -am verify` | BUILD SUCCESS |
| Surefire: `NotificationFoundationConfigurationTest` | **18 passed**, 0 failed/errors/skipped |
| Failsafe: `NotificationFoundationIT` | **19 passed**, 0 failed/errors/skipped |
| Total | **37 passed, 0 skipped** |
| PostgreSQL Testcontainer | real `postgres:17.12-alpine3.23`; fresh V1 executed as SQL |
| Mailpit Testcontainer | real `axllent/mailpit:v1.34.0`; test-only SMTP message captured and checked via API |
| Disabled full application startup | Kafka and SMTP deliberately unreachable; health UP; no listener containers |
| Legacy nonempty schema safety | disposable fixture rejected without baseline; original fixture row preserved |
| Flyway clean protection | real clean request rejected as disabled |
| Compose validation | `docker compose -f infra/dev/compose.yml --profile notifications config --quiet` succeeded |
| Secret helper idempotency | executed twice in isolated `target/secret-helper-smoke`; 5 files created, every existing file preserved; real infra secrets untouched |
| Managed dependencies | Notification dependency tree: Spring Kafka 4.1.0, Kafka client 4.2.1, Mail starter 4.1.0; no Kafka version override |
| Packaged JAR inspection | executable main class present; 0 private application-local/secrets entries |
| Diff whitespace check | `git diff --check` passed |

أول verify كشفت Failsafe main-class discovery عند استخدام repackaged Boot JAR. أصلحنا classesDirectory إلى original compiled output وأضفنا explicit SpringBootTest application class، ثم أعدنا **verify كاملة** ونجحت النتائج أعلاه. هذا test/build configuration fix، وليس bypass للاختبارات.

الأدلة المحلية يولدها Maven تحت `services/notification-service/target/surefire-reports/` و`target/failsafe-reports/`، بما فيها `failsafe-summary.xml`. هذه build artifacts ignored ولا تُضاف إلى Git. Docker كانت متوقفة؛ شُغّلت ثم نجحت Testcontainers. لا Docker blocker متبقٍ في هذه الجولة.

### 18.3 Exact change manifest

| File | Purpose |
|---|---|
| [services/pom.xml](../../services/pom.xml) | register Notification module |
| [notification-service/pom.xml](../../services/notification-service/pom.xml) | managed dependencies، packaging، Surefire/Failsafe |
| [NotificationServiceApplication.java](../../services/notification-service/src/main/java/com/project/notificationservice/NotificationServiceApplication.java) | application entry point |
| [NotificationProperties.java](../../services/notification-service/src/main/java/com/project/notificationservice/config/NotificationProperties.java) | explicit disabled/local destination defaults |
| [NotificationFoundationConfiguration.java](../../services/notification-service/src/main/java/com/project/notificationservice/config/NotificationFoundationConfiguration.java) | fail-closed Phase 1 and Mailpit safety checks |
| [application.properties](../../services/notification-service/src/main/resources/application.properties) | independent DB/Flyway، disabled Kafka/SMTP paths، loopback health |
| [V1__create_notification_schema.sql](../../services/notification-service/src/main/resources/db/migration/V1__create_notification_schema.sql) | Notification-owned schema only |
| [NotificationFoundationConfigurationTest.java](../../services/notification-service/src/test/java/com/project/notificationservice/config/NotificationFoundationConfigurationTest.java) | configuration safety tests |
| [NotificationFoundationIT.java](../../services/notification-service/src/test/java/com/project/notificationservice/NotificationFoundationIT.java) | actual PostgreSQL/Mailpit/startup/schema verification |
| [compose.yml](../../infra/dev/compose.yml) | optional Notification DB/Mailpit profile and new volumes |
| [Initialize-Secrets.ps1](../../infra/dev/Initialize-Secrets.ps1) | add Notification password file without overwriting others |
| [.env.example](../../infra/dev/.env.example) | non-secret Notification/Mailpit image/port defaults |
| [Infrastructure README](../../infra/dev/README.md) | Phase 1 startup, environment and verification instructions |
| [SPRINT7_REFERENCE.md](SPRINT7_REFERENCE.md) | approved clarifications، Phase 1 status and evidence |

### 18.4 Review outcome and boundaries

Phase 1 foundation is ready for review. There is no remaining Phase 1 execution blocker. Notification V1 has been executed against disposable test databases only; the new development Compose service definitions were validated, not started by this round. No Windows database or existing secret file was modified.

Booking/Payment/Auth source and applied migrations remain unchanged. Their regression suites were **not rerun** for this isolated foundation patch; no claim is made about a new full-project test count. Actual Kafka ingestion, offset/error-handler behavior، Auth HTTP authorization، worker snapshot reuse، UNKNOWN recovery وscheduled delivery await their respective phases and tests. Do not start Phase 2 until explicitly authorized. No commit or push.

**Documentation-only scope update — 2026-11-28:** أضيفت Phase 7 النهائية كـPLANNED / NOT IMPLEMENTED بطلب المستخدم. لا تغييرات على تنفيذ Phase 1 أو Flyway أو Docker/configuration في هذه الجولة، ولا Maven rerun أو real SMTP tests أو رسائل فعلية. نتائج الـ37 اختبار أعلاه evidence سابقة لـPhase 1 فقط، وليست إثباتًا لأي جزء من Phase 7.

<a id="s19"></a>
## 19. Historical Phase 2 — Durable Kafka Ingestion: Implementation and Evidence

> Historical checkpoint only. Its stop-after-Phase-2 instructions and unimplemented later phases describe the earlier authorization, not this round. Current status/evidence is in section 20.

**Implemented and verified 2026-11-28, Asia/Amman; ready for review. Phase 3 has not started.**

### 19.1 Focused Phase 1 review before implementation

- راجعنا الـsource الفعلي والـV1 CHECK/FK/unique constraints وdisabled-startup guards وSurefire/Failsafe evidence السابقة: 37 passed في Phase 1، وليست execution جديدة في ذلك الوقت.
- لم نجد correctness blocker: PK eventId وUNIQUE email eventId وquarantine coordinates تدعم atomicity/idempotency المطلوبة، وtransaction-free disabled startup اختُبرت فعليًا.
- classifier/handler APIs أُعيد فحصها من installed JAR عبر `javap`، وMaven dependency tree تثبت Boot 4.1.0 / Spring Kafka 4.1.0 / Kafka client 4.2.1. لا Kafka version override.

### 19.2 Final execution flow and guarantees proven

`Raw record → strict validation → short REQUIRES_NEW / READ_COMMITTED DB transaction → COMMIT → manual Kafka ACK`.

- valid new event: original payload + separately normalized semantic envelope في inbox، وintent واحدة مع generated-once notification ID/Message-ID بنفس المعاملة.
- duplicate eventId: INSERT ON CONFLICT تنتظر competing transaction؛ statement جديدة ترى committed semantic envelope. exact semantic duplicate لا تنشئ intent؛ conflict تكتب quarantine دون تغيير الحقيقة الأولى.
- invalid content: raw key/value BYTEA محفوظتان مع safe reason وsource coordinates، ثم ACK بعد COMMIT. لا حاجة لاستخراج eventId من malformed JSON.
- PostgreSQL insert/commit/quarantine failures: no ACK، no content-error misclassification، no recovered-success/skip. Handler unlimited backoff مع recoverer ترمي عند استدعائها وall-exception retry classification.
- listener خارج DB transaction قبل المعالجة، وACK بعد رجوع transaction proxy. HTTP/SMTP غير موجودتين في pipeline الحالية.
- ingestion disabled by default؛ التفعيل الصريح يعمل. delivery true أو real destination ما زالا مرفوضين. الـTaskScheduler الوحيدة المضافة timer لإعادة consumer من backoff، وليست SMTP delivery scheduler.

### 19.3 Actual final Maven results

Command executed: `mvn -pl services/notification-service -am verify` — **BUILD SUCCESS**. Surefire XML وتقارير Failsafe و`failsafe-summary.xml` فُحصت فعلًا:

| Runner / class | Passed | Failures / errors / skipped |
|---|---:|---|
| Surefire — NotificationFoundationConfigurationTest | 21 | 0 / 0 / 0 |
| Surefire — NotificationEventListenerTest | 5 | 0 / 0 / 0 |
| Surefire — NotificationEventValidatorTest | 30 | 0 / 0 / 0 |
| **Unit total** | **56** | **0 / 0 / 0** |
| Failsafe — NotificationFoundationIT | 19 | 0 / 0 / 0 |
| Failsafe — NotificationIngestionIT | 11 | 0 / 0 / 0 |
| Failsafe — NotificationKafkaIngestionIT | 15 | 0 / 0 / 0 |
| **Integration total** | **45** | **0 / 0 / 0** |
| **Overall** | **101** | **0 / 0 / 0** |

Real infrastructure: PostgreSQL `17.12-alpine3.23`، Kafka `4.2.1` وMailpit `v1.34.0` (foundation regression only). No embedded/mock broker. تقارير البناء تحت `services/notification-service/target/` ignored؛ لا تُضاف إلى Git. الاختبارات الموجودة لـBooking/Payment/Auth لم تُشغّل في هذه الجولة؛ مصادرها لم تتغير، ولا ننسب لها نتائج جديدة.

### 19.4 Specific database and Kafka failure evidence

- Kafka delivery للأحداث الخمسة مع actual broker committed offsets وPENDING intents دون recipient/content.
- malformed UTF-8/JSON، tombstone وunsupported version تُحفظ ثم تتقدم offsets؛ السجل الصحيح التالي لا يضيع.
- SQL insertion fault وquarantine fault: **12 failed attempts** لكل منهما، أكثر من threshold الافتراضية، مع zero persisted effects وoffset ثابتة؛ بعد إزالة SQL fault تصل السجلات نفسها وما بعدها بأمان.
- deferred PostgreSQL constraint trigger يفشل **عند COMMIT**، لا بمجرد method call؛ لا ACK ولا inbox/intent ملتزمة. تمت إعادة المعالجة بعد التعافي.
- real consumer stop/recreation بعد DB COMMIT وقبل ACK، لكل من valid event وquarantine: broker offset لم تتقدم قبل التوقف؛ بعد restart replay لا تضاعف intent أو quarantine identity.
- producer replay على offsets مختلفة، semantic-format replay وconflicting payload: one original event/intent؛ conflict محفوظة؛ first payload وMessage-ID تبقيان كما هما.
- eight concurrent direct transactional ingestions، وثمانية invalid replays، وtwo independent real Kafka consumers متزامنتان عبر barrier: قيود DB تحسم event identity ولا تتكرر intent/quarantine.
- timestamp difference أقل من microsecond تظل conflict بفضل semantic envelope؛ V1-to-V2 upgrade fixture تحفظ existing rows دون invented comparison data.
- startup مع disabled consumer لا تحتاج Kafka؛ tests تفرض Boot overrides غير آمنة وتثبت أن factory الفعلية تبقى byte-array/manual-ACK/auto-commit-off.

### 19.5 Exact Phase 2 change manifest

تغييرات Phase 1 الموجودة مسبقًا بقيت محفوظة. هذه ملفات هذه الجولة فقط؛ المسارات ضمن `services/notification-service/` ما لم يذكر غير ذلك:

| File | Change / reason |
|---|---|
| [pom.xml](../../services/notification-service/pom.xml) | add managed Kafka Testcontainers dependency؛ update service description |
| [NotificationProperties.java](../../services/notification-service/src/main/java/com/project/notificationservice/config/NotificationProperties.java) | stable group ID وbounded retry delay |
| [NotificationFoundationConfiguration.java](../../services/notification-service/src/main/java/com/project/notificationservice/config/NotificationFoundationConfiguration.java) | allow consumer enablement؛ preserve delivery guard؛ validate group/backoff |
| [application.properties](../../services/notification-service/src/main/resources/application.properties) | explicit ingestion environment settings؛ keep defaults disabled |
| [V2__add_semantic_event_envelope.sql](../../services/notification-service/src/main/resources/db/migration/V2__add_semantic_event_envelope.sql) | additive semantic-comparison column؛ V1 unchanged |
| [NotificationKafkaConfiguration.java](../../services/notification-service/src/main/java/com/project/notificationservice/config/NotificationKafkaConfiguration.java) | raw factory، post-commit/manual ACK، non-skipping error handler |
| [NotificationEventValidator.java](../../services/notification-service/src/main/java/com/project/notificationservice/consumer/NotificationEventValidator.java) | five exact v1 contracts، safe parse rejection، semantic normalization |
| [NotificationEventListener.java](../../services/notification-service/src/main/java/com/project/notificationservice/consumer/NotificationEventListener.java) | parse/persistence separation، no premature ACK، safe DB error propagation |
| [NotificationIngestionService.java](../../services/notification-service/src/main/java/com/project/notificationservice/service/NotificationIngestionService.java) | service interface؛ listener/tests تعتمد على contract وفق نمط المشروع |
| [NotificationIngestionServiceImpl.java](../../services/notification-service/src/main/java/com/project/notificationservice/service/impl/NotificationIngestionServiceImpl.java) | service implementation؛ actual atomic SQL transactions وdedup/conflict/quarantine؛ transaction annotations محفوظة |
| [NotificationFoundationConfigurationTest.java](../../services/notification-service/src/test/java/com/project/notificationservice/config/NotificationFoundationConfigurationTest.java) | update enablement contract؛ group/backoff safety |
| [NotificationFoundationIT.java](../../services/notification-service/src/test/java/com/project/notificationservice/NotificationFoundationIT.java) | fresh schema now includes additive V2؛ retain Phase 1 regression |
| [EventFixtures.java](../../services/notification-service/src/test/java/com/project/notificationservice/EventFixtures.java) | test-only actual producer-shaped fixtures |
| [NotificationEventValidatorTest.java](../../services/notification-service/src/test/java/com/project/notificationservice/consumer/NotificationEventValidatorTest.java) | valid/malformed/unsupported/semantic cases |
| [NotificationEventListenerTest.java](../../services/notification-service/src/test/java/com/project/notificationservice/consumer/NotificationEventListenerTest.java) | ACK ordering، DB/quarantine failure، ambient TX guard |
| [NotificationIngestionIT.java](../../services/notification-service/src/test/java/com/project/notificationservice/NotificationIngestionIT.java) | real committed DB states، concurrency، rollback/COMMIT، migration upgrade |
| [NotificationKafkaIngestionIT.java](../../services/notification-service/src/test/java/com/project/notificationservice/NotificationKafkaIngestionIT.java) | real delivery/offsets/restarts/retry thresholds/two consumers |
| [infra/dev/README.md](../../infra/dev/README.md) | actual ingestion startup، safe group/database pairing، metadata inspection |
| [SPRINT7_REFERENCE.md](SPRINT7_REFERENCE.md) | source-aligned current status، refinement، tests and review handoff |

### 19.6 Refinement, remaining risks and stop boundary

**Documented refinement from the original V1-only foundation:** V2 persists the full semantic comparison basis separately. V1 SHA-256 remains `1CE5DFF9877DFADC8CC82608E584A8B05F149AB04E78C21BD47559FD790B609A`. No applied Booking/Payment migration, producer payload or business rule was modified. Migrations ran only against disposable Notification test databases/fixture schemas; no existing Windows database was accessed or migrated.

No remaining Phase 2 blocker was found. Processing is at-least-once with durable logical intent deduplication، وليس exactly-once Kafka/email. Persistent database faults deliberately block ingestion until corrected؛ no skip/DLT/retention/reconciliation feature added. Counterpart instances must share both consumer group and Notification database. Health still describes the foundation/database، not complete consumer liveness monitoring. Legacy NULL comparison rows and quarantine coordinate conflicts require operator investigation؛ no automatic evidence replacement.

Auth contact resolution، account eligibility enforcement، template rendering، SMTP worker/scheduler وReal SMTP **not implemented**. Only Phase 1's test-only Mailpit smoke sender runs during regression. Intents remain pending for later phases. Phase 2 is ready for review؛ do not start Phase 3 without authorization. No commit/push.

---

<a id="s20"></a>
## 20. Historical Implementation, Operations and Phase 5–6 Evidence — 2026-12-02

**Historical checkpoint:** this section records the Phase 5–6 implementation and execution at that time. Its no-new-migration/Mailpit-only/Phase-7-not-authorized statements refer to that earlier round. Section 21 supersedes it for current Phase 7 configuration, V3 and test counts; historical results remain separate.

### 20.1 Actual execution path and source responsibilities

```mermaid
sequenceDiagram
    participant P as Booking / Payment Publisher
    participant K as Kafka
    participant C as NotificationEventListener
    participant N as Notification PostgreSQL
    participant W as NotificationDeliveryWorker
    participant A as Auth Contact HTTP
    participant S as Mailpit SMTP
    P->>K: Original eventId / envelope, confirmed ACK
    K->>C: Raw key/value bytes
    C->>N: REQUIRES_NEW inbox + one intent, or quarantine
    N-->>C: COMMIT
    C-->>K: Offset ACK
    W->>N: Recover bounded leases; claim one due PENDING
    N-->>W: PREPARING + fresh token COMMIT
    alt No prepared snapshot
        W->>A: SERVICE contact lookup, no DB transaction
        A-->>W: eligible recipient / safe failure decision
    else Snapshot already saved
        W->>W: Reuse recipient/content; no Auth lookup or rerender
    end
    W->>N: Fenced snapshot + SENDING, renewed lease
    N-->>W: COMMIT
    W->>S: Stable Message-ID, one recipient; no DB transaction
    S-->>W: Confirmed acceptance / rejection / uncertain result
    W->>N: Short fenced result transaction
```

**بالعربي:** Kafka ACK تعني أن مسؤولية الإشعار حُفظت محليًا، لا أن البريد أُرسل. بعد ذلك PostgreSQL تقود دورة التسليم. لا نرجع إلى Booking أو Payment لتغيير حالة تجارية بسبب فشل إشعار، ولا نعيد financial operations لكي نعيد إرسال بريد.

| Responsibility | Actual class / boundary |
|---|---|
| Strict contracts | `consumer/NotificationEventValidator`; five v1 contracts, raw UTF-8, exact fields, key/producer/topic identity |
| Durable ingestion | `NotificationIngestionServiceImpl`; REQUIRES_NEW / READ_COMMITTED / 5-second transaction; inbox + intent atomic |
| Commit then ACK | `NotificationEventListener` returns from the transactional proxy before manual ACK; all persistence failures remain retryable |
| Dedup/conflicts | `event_id` PK and unique intent; normalized semantic JSON detects conflicting reuse; unique rejected topic/partition/offset |
| Contact API | Auth `InternalUserContactController` → `UserNotificationContactServiceImpl`; read-only transaction, minimal DTO |
| SERVICE isolation | exact GET internal path + `sub=notification-service`, `role=SERVICE`, `type=SERVICE`, valid signature/expiry; no CUSTOMER lookup fallback |
| Contact HTTP | `NotificationContactServiceImpl`; one bounded request outside DB transaction, fresh 60-second SERVICE JWT; optional bean disabled by default |
| Templates | `NotificationTemplateServiceImpl`; deterministic text/escaped HTML, template version 1, persisted payload and occurrence time only |
| Delivery persistence | `delivery/store/JdbcNotificationDeliveryStore`; REQUIRES_NEW / READ_COMMITTED / 5-second transactions, no network |
| Orchestration | `delivery/NotificationDeliveryWorker`; rejects ambient DB transactions; per-instance overlap guard; stops new claims on context close |
| SMTP | `delivery/smtp/SmtpEmailSender`; Spring Mail session/MIME infrastructure, explicit Angus SMTP replies, bounded executor with no queued backlog |
| Scheduling | `NotificationDeliveryJob` on dedicated `notificationDeliveryScheduler`; conditional delivery opt-in, independent of Kafka retry timer |

`DeliveryClaim`, `PreparedEmail` and `SmtpResult` live in `delivery/model`. Application service interfaces and implementations remain in `service/` and `service/impl/`. No JPA was introduced into Notification, and no generic messaging/provider framework was added.

### 20.2 Effective delivery policy and transaction/failure review

| Setting | Default / meaning |
|---|---|
| Consumer / contact / delivery | all disabled by default; delivery requires contact enablement |
| Claim size | one notification per worker cycle; recovery limited to 20 expired rows |
| Preparation / sending lease | 60 seconds each; renewed at committed SENDING |
| Auth connection / request timeout | 5 seconds each |
| SMTP connection / read / write timeout | 5000 ms each, validated within 1–30000 ms |
| Overall SMTP task deadline | 30 seconds; configurable within 1–60 seconds |
| Retry | exponential 10s base, capped at 15m; default maximum five claimed attempts, including preparation failures |
| Scheduler delay | fixed delay 1 second, configurable within 100ms–60s |
| Budget guards | preparation lease covers connect + request + 15s DB/margin; sending lease covers overall SMTP deadline + 10s |
| Destination | immutable `local-mailpit`; only MAILPIT mode/local hosts accepted |
| Message-ID | generated once at intent insert: `<notificationId@notifications.airline.invalid>`; persisted before any SMTP |

`PREPARING → SENDING` persists recipient/subject/text/HTML together, retains `prepared_at` on retries and compares an existing snapshot before accepting it. A failed/ambiguous transaction return prevents that caller from invoking SMTP. Every result update checks status, destination, token and a live lease.

SMTP classification uses **phase and protocol evidence**, not a generic Java exception:

- MIME construction fails before any network: definitive failure.
- Connection failure before `sendMessage`: safe retry; explicit authentication rejection is definitive failure.
- Explicit negative SMTP reply to MAIL/RCPT/DATA/final DATA: 4xx may retry, 5xx fails; confirmed partial acceptance is never treated as safe retry.
- Disconnect, timeout, interruption or unclassified failure after sending may have begun: UNKNOWN.
- Confirmed DATA ACK: ACCEPTED. A result DB failure leaves durable SENDING/SENT uncertainty; it never invokes SMTP again immediately.
- Expired PREPARING returns to PENDING, or FAILED if attempts are exhausted. Expired SENDING becomes UNKNOWN regardless of retry count.
- SQL fencing cannot cancel an already-sent SMTP request. Late results cannot overwrite recovered/reviewed state; another worker does not automatically resend UNKNOWN.

Safe retry means the stored recipient/content remain frozen even if Auth changes afterward. Before the first snapshot, contact is resolved from the current Auth account. The approved domain policy skips **all five** notices for non-ACTIVE accounts, including financial notices. Missing users/invalid email/unauthorized contact responses become FAILED; transient Auth failures defer until the configured attempt cap. There is no automatic FAILED remediation worker.

### 20.3 Exactly what Phase 5 exercises

[`NotificationPipelineIT`](../../services/notification-service/src/test/java/com/project/notificationservice/NotificationPipelineIT.java) starts actual compiled Auth, Booking and Payment applications in separate JVMs via the test-only [`IsolatedServiceProcess`](../../services/notification-service/src/test/java/com/project/notificationservice/integration/IsolatedServiceProcess.java). Their production runtime code and configurations are used with explicit isolated datasource overrides. Runtime classpaths are generated by Maven; producer/security code is not copied into Notification tests.

- Actual PostgreSQL 17.12, Kafka 4.2.1 and Mailpit 1.34.0 Testcontainers use random host ports. Auth/Booking/Payment each use a separate fresh database on the isolated test PostgreSQL server; Notification uses its own database. No existing Windows database is accessed.
- **Publisher-based tests:** valid current-contract payload fixtures are inserted into each service's real `outbox_events`. The actual enabled producer jobs claim them, send using the real publisher/store, receive Kafka ACK and persist PUBLISHED. Notification consumes from real topics and asserts committed inbox/PENDING intent **before** manually invoking the real delivery worker.
- All five event types verify persisted payload/source/UTC time, Auth SERVICE resolution through the actual HTTP/security/repository path, Mailpit recipient/subject/text/HTML/Message-ID, and committed SENT.
- **Fixture-driven replay:** a test Kafka producer redelivers the original envelope on multiple partitions to two running Notification application contexts. A new context starts against the same group/DB for restart coverage. Committed group offsets catch up; one logical inbox/intent and one accepted email remain.
- **Actual Kafka outage:** the isolated broker is paused while a restarted actual Booking publisher attempts work. Its real send failure leaves a retryable durable outbox row. Unpausing restores PUBLISHED → inbox → Mailpit without regenerating event identity.
- **Actual Auth outage:** stop/restart the isolated Auth JVM; the already-published event and local intent survive. Actual inactive/missing/invalid contact and invalid signature/wrong service paths prevent email as specified.
- **PostgreSQL failure injection:** a real trigger rejects ingestion. A synchronized safe diagnostic proves the consumer attempted it; no inbox/intent or premature offset ACK appears. Removing the trigger restores delivery. This simulates a database transaction failure, not a physical PostgreSQL server outage.
- **SMTP failure fixture:** the real sender talks to a controlled loopback SMTP dialogue for explicit temporary rejection and DATA acceptance with a dropped reply. These are fixture-driven SMTP failures, not a claim that Mailpit emulates provider faults. Safe retry uses the same snapshot/Message-ID; UNKNOWN is never automatically resent.
- HTTP/SMTP adapters are checked for no active DB transaction; SMTP entry checks committed SENDING. Booking/Payment domain-table sentinel fixtures and Payment attempt/webhook/idempotency tables are compared before/after every case and remain unchanged. These sentinels do not establish a business-state correspondence with the seeded Outbox events.

**Not exercised as full business E2E:** no browser/create-booking/Flight reservation request, Stripe checkout, live Stripe verification, webhook-to-financial transition or real refund API is invoked by this suite. Source Outbox rows are seeded fixtures. Booking terminal-event atomicity and Payment financial/webhook/refund invariants are verified separately by their own regression suites. “Publisher-to-Mailpit integration” is the correct claim; “complete Stripe-to-email E2E” is not.

Phase 4's real delivery/scheduler tests remain part of regression. The cross-service suite deliberately holds delivery until committed intent assertions; it does not use the scheduler to race those assertions.

### 20.4 Execution evidence — current round

Targeted development runs: the corrected pipeline + manual-review suite completed **12 unit tests and 47 integration tests**, no failures/errors/skips. Initial test harness setup failures (AdminClient timeout mismatch) were corrected before this successful run; earlier incomplete/failed runs are not passing evidence.

**Full four-service clean regression: BUILD SUCCESS**, completed 2026-12-02 **17:43:51 Asia/Amman**, elapsed **05:29**. Actual XML was inspected for both test plugins in each service; every Failsafe summary has zero failures/errors/skips/flakes and `timeout=false`.

| Service | Surefire discovered | Surefire passed | Surefire skipped/disabled | Failsafe integration passed | Total passed | Failures / errors |
|---|---:|---:|---:|---:|---:|---|
| Auth | 1 | 1 | 0 | 17 | 18 | 0 / 0 |
| Booking | 129 | 129 | 0 | 98 | 227 | 0 / 0 |
| Payment | 132 | 131 | 1 | 61 | 192 | 0 / 0 |
| Notification | 133 | 133 | 0 | 94 | 227 | 0 / 0 |
| **Total** | **395** | **394** | **1** | **270** | **664** | **0 / 0** |

Exactly **665 discovered, 664 passed, one disabled/skipped**. The one skipped testcase is the unchanged `PaymentServiceApplicationTests.contextLoads`, annotated `@Disabled` because it requires live PostgreSQL/Stripe credentials. It is the same testcase counted as both disabled and skipped, not two omissions. No integration test was skipped. The actual isolated Payment application also started in the pipeline suite; this does not make the legacy smoke test executed.

Notification's 94 integration cases comprise `NotificationDeliveryIT` **32**, `NotificationDeliverySchedulingIT` **1**, `NotificationFoundationIT` **19**, `NotificationIngestionIT` **11**, `NotificationKafkaAutoStartupIT` **1**, `NotificationKafkaIngestionIT` **15**, and `NotificationPipelineIT` **15**. Source invariants remain covered by Booking's confirmed/expired/cancelled atomicity/store/Kafka tests and Payment's financial/refund/inbox-concurrency/migration/store/Kafka tests.

Historical Phase 5–6 artifacts were `services/notification-service/target/phase56-regression.log`, `phase56-test-summary.json` and each service's XML reports. Those ignored artifacts may be removed by later `clean` builds; the table above records that completed execution. The JSON totals were derived from XML, not estimates. Use section 21's current log/XML for the latest verification.

Final scope/operations checks: exactly the five files in section 20.9 changed from the start-of-round hash baseline; no files were removed. Production code, infrastructure and applied migrations were unchanged. The four packaged service JARs contained zero private `application-local.properties`/`.secrets` entries. Compose `--profile notifications config --quiet` succeeded (configuration validation only, not a development-stack deployment), all local Markdown links resolved, and the isolated pipeline application JVMs were no longer running after test teardown.

The earlier Phase 3 report (162 across Notification/Auth) and Phase 4 report (211 Notification) are historical execution evidence. They must not be added to current totals or presented as newly executed tests.

### 20.5 Reproducible isolated verification

Prerequisites: Java 17, Maven, running Docker Desktop/Linux containers; sufficient memory for Kafka, PostgreSQL, Mailpit and three bounded-heap application JVMs. Compose development services and existing Windows databases are not test prerequisites.

From repository root, the clean regression command builds each actual service and its runtime classpath before Notification executes:

```powershell
mvn -pl services/auth-service,services/booking-service,services/payment-service,services/notification-service -am clean verify dependency:build-classpath '-Dmdep.outputFile=target/e2e-classpath.txt'
```

To run Notification by itself on a fresh checkout, prepare the other actual application artifacts first (this step skips tests; it is **build preparation**, never test evidence):

```powershell
mvn -pl services/auth-service,services/booking-service,services/payment-service -am package dependency:build-classpath '-DskipTests' '-Dmdep.outputFile=target/e2e-classpath.txt'
mvn -pl services/notification-service -am verify
```

The pipeline test fails clearly if its actual application classes/runtime classpaths are missing; it is not silently disabled or replaced by a mocked publisher. Rebuild preparation after changing source/dependencies. Test child environments remove inherited Spring/JWT/Stripe/Kafka configuration and Java-agent overrides; datasource/Flyway URLs are explicitly pinned to disposable containers. Child logs are under Notification `target/pipeline-*-service.log`. The fixture keys/passwords are public test-only values, never real credentials. Test processes are stopped on exit, including failed startup.

Reports live in each service's `target/surefire-reports/TEST-*.xml` and `target/failsafe-reports/TEST-*.xml`, plus `failsafe-summary.xml`. Inspect them; `*IT` discovery is handled by Failsafe, not inferred from a Surefire-only run. Disabled/skipped tests must be reported separately from passes. No retry or exclusion flag is used to hide failed tests.

### 20.6 Local Mailpit operations — safe explicit enablement

From repository root, reuse the existing infrastructure and secrets helper. It preserves existing secret files; never print their contents:

```powershell
./infra/dev/Initialize-Secrets.ps1
docker compose -f infra/dev/compose.yml --profile notifications up -d --wait kafka notification-db mailpit
./infra/dev/Initialize-Topics.ps1
docker compose -f infra/dev/compose.yml --profile notifications ps
```

Kafka topics are `booking.events.v1` and `payment.events.v1`; `Initialize-Topics.ps1` is the existing idempotent topic provisioner and rejects incompatible existing partition/replication settings. Mailpit SMTP is `127.0.0.1:1025`, UI `http://127.0.0.1:8025`; Kafka host listener is `127.0.0.1:19092`. Check configured port overrides in `infra/dev/.env` if changed. No volume deletion or topic/group reset is required.

Set Notification's separate datasource and inspect the durable ingestion path first:

```powershell
$env:NOTIFICATION_DB_URL='jdbc:postgresql://127.0.0.1:15436/notification_db'
$env:NOTIFICATION_DB_USERNAME='notification_owner'
$env:NOTIFICATION_DB_PASSWORD=[IO.File]::ReadAllText((Join-Path (Get-Location) 'infra/dev/.secrets/notification_db_password.txt')).Trim()
$env:KAFKA_BOOTSTRAP_SERVERS='127.0.0.1:19092'
$env:NOTIFICATION_CONSUMER_GROUP_ID='notification-service-local-v1'
$env:NOTIFICATION_CONSUMER_ENABLED='true'
$env:NOTIFICATION_CONTACT_ENABLED='false'
$env:NOTIFICATION_DELIVERY_ENABLED='false'
mvn -pl services/notification-service spring-boot:run
```

For delivery, stop that process normally, configure the intended local Auth instance at port 7171 and supply its matching HMAC key through the environment/IDE secret store. No key is committed or printed:

```powershell
$env:NOTIFICATION_AUTH_URL='http://127.0.0.1:7171'
# Set NOTIFICATION_AUTH_JWT_SECRET securely to the key used by this Auth instance.
$env:NOTIFICATION_CONTACT_ENABLED='true'
$env:NOTIFICATION_DELIVERY_ENABLED='true'
$env:NOTIFICATION_SMTP_HOST='127.0.0.1'
$env:NOTIFICATION_SMTP_PORT='1025'
mvn -pl services/notification-service spring-boot:run
```

In IntelliJ use the same environment variables and `NotificationServiceApplication`; do not set global real-SMTP overrides. Auth must contain the intended local ACTIVE test user. Booking/Payment publishers remain their existing explicit opt-ins (`OUTBOX_PUBLISHER_ENABLED=true`) in their own processes; use their Sprint 6 local instructions and the intended database. **Do not start Payment against an unadopted legacy Windows payment_db:** explicit baseline/migration review remains separate; nothing here authorizes executing it. Notification must never read business databases directly.

For a fully fresh local Auth database, the existing optional `auth-db` container under profile `databases` provides `auth_service` on port 15432 with owner `auth_owner`; configure Auth datasource explicitly and use its password file. This creates a separate development database, not a reset/adoption of existing Windows Auth data. Do not change an existing Auth datasource casually.

Useful read-only Notification SQL (do not select recipient/content for routine logs):

```sql
SELECT status, count(*), min(created_at) AS oldest_created_at
FROM email_notifications GROUP BY status ORDER BY status;
SELECT notification_id,event_id,destination_id,message_id,status,attempt_count,
       next_attempt_at,locked_until,send_started_at,last_error_code,updated_at
FROM email_notifications WHERE status IN ('FAILED','UNKNOWN','PREPARING','SENDING')
ORDER BY created_at LIMIT 100;
SELECT reason_code,count(*) FROM rejected_messages GROUP BY reason_code;
```

`GET http://127.0.0.1:7175/actuator/health` is the minimal health surface; no notification/admin API exists. Health UP alone does not prove Kafka delivery, recipient eligibility or SMTP availability. Existing committed intents may continue while Kafka is unavailable. Disable delivery and stop workers for manual review; do not reset consumer offsets to resend one email.

### 20.7 UNKNOWN operator review — actual SQL contract

Use [`UNKNOWN_REVIEW.sql`](UNKNOWN_REVIEW.sql), **not a migration**, only against Notification DB:

1. Disable/stop delivery in **all** instances and wait for all old SMTP operations to finish/terminate. Lease expiry is not proof that an old request ended. The database cannot verify external worker quiescence; this is an explicit operator prerequisite.
2. Read the committed UNKNOWN row, original Message-ID, send attempt time and exact UTC `updated_at`. Inspect Mailpit/provider evidence without publishing recipient/content in logs. Mailbox deletion/retention can erase evidence; absence alone is not proof of non-acceptance.
3. Decide SENT only with acceptance evidence; PENDING only for proven non-acceptance or an explicitly recorded acceptance of duplicate risk; SKIPPED for suppression. Otherwise leave UNKNOWN unchanged.
4. Invoke psql with `notification_id`, `decision`, `operator`, nonblank evidence `reason`, `accepted_at` and the exact `expected_updated_at` that was reviewed. The script locks the row and conditionally updates only UNKNOWN/local-mailpit with that timestamp. Exactly one updated row is expected; zero requires fresh review, never forced overwrite.
5. Recipient/content/destination/eventId/Message-ID are preserved. SENT stores the verified acceptance time; the other decisions leave `sent_at` null. Operator/time/reason are stored atomically in the row. Those fields retain the **latest** review, not an append-only audit history; retain the execution/evidence externally.
6. Verify the committed result before resuming workers. Requeue does not call Auth again once a snapshot exists. Never modify the inbox, producer Outbox, financial state or Kafka offsets for this operation.

The SQL is exercised through real `psql` inside disposable PostgreSQL: all three decisions, audit and snapshot preservation, replay after resolution, refusal to overwrite SENDING, refusal to apply an old UNKNOWN timestamp to a newer attempt, and stale worker result fencing. The timestamp condition is the focused hardening introduced in this round; schema and production state machine are unchanged.

### 20.8 Security review, guarantees and remaining gaps

- Raw payloads/SQL parameters/recipient/content/JWT are not added to application diagnostics. Database failures are reduced to safe identifiers/stage/type and validated SQLSTATE in ingestion. SMTP provider text/stack traces are not logged by the worker.
- Notification private local configuration is excluded from packaged artifacts; datasource/JWT secrets are placeholders. Test classpaths and child logs remain in ignored `target/`, not source control. Do not enable protocol debug, JDBC bind logging or broad body logging with real data.
- Local-only host/mode/destination guards reject remote SMTP, unsupported protocol/routing overrides and unbounded timeouts. These are Mailpit-only controls; future production activation safeguards are not claimed implemented.
- HMAC SERVICE trust follows the existing minimal service-token design. It is not a new centralized issuer/rotation system. CUSTOMER authentication is preserved and exercised by Auth regression.
- No new Notification migration, domain states, event fields, business callbacks or recovery subsystem. Applied migrations and Booking/Payment source are unchanged in this round. All financial/booking tests run separately; Notification failure does not roll them back or invoke them again.
- At-least-once Kafka delivery with durable local deduplication does **not** imply exactly-once email. Stable Message-ID is a trace identifier, not provider deduplication. UNKNOWN may mean an accepted email or an unsent email; conservative handling trades possible delay/missing mail for fewer automatic duplicates.
- No guaranteed cross-topic/email arrival order, bounce tracking, delivered/read confirmation, retention cleanup, historic replay outside Kafka retention, FAILED remediation worker or production SMTP provider. Persisted PII requires normal DB access/backup/retention controls. Old Mailpit data is never authorization to send to real recipients.
- The cross-service suite seeds Outbox fixtures and domain-table sentinels; it is not full Stripe/Flight/browser E2E. Full physical Notification-database server loss and backup restoration are not newly simulated by it; real transaction/commit failure behavior is covered.
- Sprint 7 remains open pending **Phase 7**, unless the user explicitly defers it. Stop here for review; no commit/push and no real emails.

### 20.9 Current-round file-change manifest

| File | Why |
|---|---|
| `services/notification-service/src/test/java/com/project/notificationservice/NotificationPipelineIT.java` | New actual producer/Auth/Kafka/PostgreSQL/Mailpit integration and boundary-failure tests; fixture-vs-business scope explicit |
| `services/notification-service/src/test/java/com/project/notificationservice/integration/IsolatedServiceProcess.java` | Test-only actual JVM launcher with isolated configuration, bounded readiness/shutdown and generated Maven classpaths |
| `services/notification-service/src/test/java/com/project/notificationservice/NotificationDeliveryIT.java` | Bind existing manual review tests to reviewed timestamp; add active/newer-attempt and stale-result coverage |
| `docs/SPRINT-7/UNKNOWN_REVIEW.sql` | Conditional expected_updated_at guard prevents stale operator evidence from resolving a newer attempt |
| `docs/SPRINT-7/SPRINT7_REFERENCE.md` | Update current truth, preserve historical phase evidence, record operations/failure matrix/source map/regression and Phase 7 gate |

Existing Phase 1–4 local changes were preserved, including the approved delivery package organization. No other reference document is introduced. No Booking/Payment/Auth production code or infrastructure changes are needed for this round.

---

<a id="s21"></a>
## 21. Phase 7 — Configurable SMTP, Local Profiles and Safety Verification

**Current authorization:** implement REAL_SMTP configuration and isolated verification only. The subsequent local-profile clarification follows Booking/Payment's shared/private/example convention. No real credentials, live-recipient email, real-provider activation, DNS changes, deployment, commit or push occurred. Live acceptance is **NOT RUN by explicit user instruction**, not a silently skipped automated test. This section supersedes earlier Mailpit-only/no-new-migration implementation statements.

### 21.1 Two explicit modes, one existing delivery implementation

- `LOCAL_MAILPIT` is the default. It accepts only the existing loopback/`mailpit` capture destination `local-mailpit`, without SMTP credentials/authentication or TLS. Mailpit remains capture-only; no relay is configured.
- `REAL_SMTP` requires separate explicit `notification.delivery.real-enabled=true`, valid authentication credentials, a distinct `real-smtp-*` destination, verified-sender attestation, one exact recipient mailbox, mandatory verified TLS and a fixed UTC `email-not-before`.
- Consumer/contact/delivery are independently disabled by default. Delivery still requires contact enablement. Mode selection alone never satisfies the real activation guards, and a disabled delivery flag creates no worker/job/sender bean.
- The previous internal mode name `MAILPIT` is replaced by `LOCAL_MAILPIT`; do not keep an old explicit `MAILPIT` override. Existing database destination IDs and Message-IDs are unchanged.

`delivery/smtp/MailpitSmtpSender` was minimally renamed to `SmtpEmailSender` in the same package. It still uses the existing Spring Mail session/MIME infrastructure and explicit SMTP acceptance evidence. The only sender identity change is externally configured `From`, pinned to the destination. No Kafka Consumer, transactional inbox, state machine, event contract, generic provider abstraction or new service was introduced.

The worker applies `NotificationDeliveryPolicy` before contact resolution, before committed SENDING, and the sender checks it again before submitting SMTP. Disallowed/historical/unverifiable work becomes SKIPPED with a safe code before SMTP. Existing snapshots are compared and never replaced. Existing safe retry, interruption, shutdown, fencing and UNKNOWN semantics remain unchanged.

### 21.2 Configuration ownership: shared, private local and separate real SMTP

This mirrors the existing convention: Booking's private local file overrides database password/JWT; Payment's overrides database username/password/JWT/Stripe settings. Values were not copied or printed.

| File | Responsibility and source-control behavior |
|---|---|
| `src/main/resources/application.properties` | Shared environment aliases, validated bounds/Flyway settings and disabled consumer/delivery/real flags. No guessed business/local datasource. Without explicit endpoints, optional Kafka/Auth/SMTP use unavailable loopback port 1. |
| `src/main/resources/application-local.properties` | Actual private developer overrides, gitignored by existing root rules and excluded from JAR by existing parent `maven-jar-plugin` rules. Created from the safe example with environment references only; no secret was copied from another service. |
| `src/main/resources/application-local.example.properties` | Safe checked-in template: Notification PostgreSQL 15436, Kafka 19092, Auth 7171, Mailpit 1025. Consumer/contact/delivery and real activation remain disabled. |
| `src/main/resources/application-real-smtp.example.properties` | Separate, non-autoloaded configuration template for a future reviewed EXTERNAL file. It contains placeholders and disabled activation, not live credentials. It intentionally fails REAL_SMTP validation until configured/approved; it is not a runnable activation shortcut. |

The `.gitignore` and parent POM already provide private-local protection, so neither needed editing. Maven may copy the private file into ignored `target/classes` for development/profile execution; the JAR excludes it. Do not place real SMTP credentials in resources, examples, Kafka or notification content. A future real configuration belongs outside the repository or in a secret store.

Without `local`, the datasource must be supplied explicitly through the existing properties/environment; no Windows PostgreSQL fallback is selected. With `local`, the separate Notification Docker DB is the default. A missing local password requires supplying `NOTIFICATION_DB_PASSWORD` or editing only the ignored private copy. The placeholder example is never automatically used as a secret.

The local-profile adjustment changed configuration/test/docs only: no additional Java business/delivery changes or migration edits were made during that adjustment. The Phase 7 V3 below was already implemented before that clarification and was preserved.

### 21.3 Actual property names and transport settings

| Existing property / environment alias | LOCAL_MAILPIT | REAL_SMTP requirement |
|---|---|---|
| `notification.delivery.enabled` / `NOTIFICATION_DELIVERY_ENABLED` | false default | remains false until explicit approved activation |
| `notification.delivery.mode` / `NOTIFICATION_DELIVERY_MODE` | `LOCAL_MAILPIT` | `REAL_SMTP` |
| `notification.delivery.real-enabled` / `NOTIFICATION_REAL_SMTP_ENABLED` | false | explicit true required; not enabled for a live provider in this round |
| `notification.delivery.destination-id` / `NOTIFICATION_DELIVERY_DESTINATION_ID` | `local-mailpit` | distinct `real-smtp-*` ID; never relabel existing work |
| `notification.delivery.sender` / `NOTIFICATION_SMTP_FROM` | safe `.invalid` capture sender | exact verified sender mailbox, not display-name/header input |
| `notification.delivery.sender-verified` / `NOTIFICATION_SMTP_SENDER_VERIFIED` | false | explicit attestation after provider verification, not DNS proof by the application |
| `notification.delivery.recipient-allowlist` / `NOTIFICATION_REAL_RECIPIENT_ALLOWLIST` | unused | exactly one mailbox for controlled testing; exact/case-sensitive equality, no wildcard/alias substitution |
| `notification.delivery.email-not-before` / `NOTIFICATION_EMAIL_NOT_BEFORE` | unused | fixed ISO UTC timestamp ending in `Z`, never `now()` |
| `spring.mail.host`, `.port` / `NOTIFICATION_SMTP_HOST`, `NOTIFICATION_SMTP_PORT` | local profile defaults 127.0.0.1:1025 | explicit provider endpoint and port; validated hostname/port, not assumed provider acceptance |
| `spring.mail.username`, `.password` / `NOTIFICATION_SMTP_USERNAME`, `NOTIFICATION_SMTP_PASSWORD` | empty | nonblank external credentials; never stored in destination metadata |
| `mail.smtp.auth` / `NOTIFICATION_SMTP_AUTH` | false | true |
| `mail.smtp.starttls.enable` / `NOTIFICATION_SMTP_STARTTLS` | false | true for STARTTLS |
| `mail.smtp.starttls.required` / `NOTIFICATION_SMTP_STARTTLS_REQUIRED` | false | true for STARTTLS; no downgrade |
| `mail.smtp.ssl.enable` / `NOTIFICATION_SMTP_SSL` | false | true only for implicit TLS; STARTTLS flags must then be false |
| `mail.smtp.ssl.checkserveridentity` / `NOTIFICATION_SMTP_CHECK_IDENTITY` | true default | true required |
| `mail.smtp.ssl.protocols` / `NOTIFICATION_SMTP_TLS_PROTOCOLS` | irrelevant to plaintext capture | TLSv1.2/TLSv1.3 only |

All `mail.smtp.*` entries above are under `spring.mail.properties.*`. The transport remains `spring.mail.protocol=smtp` for both STARTTLS and implicit TLS; implicit TLS uses `mail.smtp.ssl.enable=true`, not a separate `smtps` property namespace. Typical provider ports are 587/465, but the configured provider port is authoritative.

The same validation inspects Boot-bound effective Spring Mail settings and directly constructed senders. It rejects inconsistent TLS, missing credentials, protocol/debug-auth logging, partial-success options, proxies, custom socket factories, JNDI/SSL bundles and `ssl.trust` bypasses. Standard JVM trust management plus hostname verification remains enabled. Startup never tests a live SMTP connection (`spring.mail.test-connection=false`). Connection/read/write bounds and the overall SMTP deadline/lease budget from Phase 4 remain in force.

### 21.4 Durable destination binding and exact historical cutoff

New additive migration: [`V3__bind_real_smtp_destinations.sql`](../../services/notification-service/src/main/resources/db/migration/V3__bind_real_smtp_destinations.sql). V1/V2 were not edited. It creates only `notification_destinations`: destination ID, REAL_SMTP mode, endpoint, TLS mode, sender, canonical cutoff text and created time. It stores **no username/password/credential** and performs no intent promotion, rewrite, deletion or business-database access.

`NotificationDestinationConfiguration` registers or compares the binding in one short REQUIRES_NEW / READ_COMMITTED transaction after Flyway and safety validation. `ON CONFLICT DO NOTHING` + a fresh statement handles concurrent startups. Endpoint/TLS/sender/cutoff changes under an existing ID reject startup before ingestion/delivery beans can start. Credential rotation is intentionally not pinned; account secrets can rotate without changing durable identity. No existing registry row is automatically updated.

The cutoff is stored as canonical Instant text to retain nanoseconds. Claim data now includes destination ID and the original persisted semantic-envelope `occurredAt`. This avoids the PostgreSQL microsecond rounding boundary where an event just before the cutoff rounds up to the cutoff in the typed column. Missing/malformed original evidence yields `EVENT_TIME_UNVERIFIABLE` and SKIPPED in real mode; processing/arrival time is not substituted.

The SQL claim continues filtering by immutable intent destination. A Mailpit backlog is not eligible for real claiming; switching back to local cannot claim real queues. Replay against an existing eventId does not create another destination-specific intent. Safe retries reuse recipient/content/Message-ID; changing the allowlist can suppress an existing snapshot but never redirect it to the newly permitted mailbox.

For any mode/destination cutover, stop consumers/workers across replicas and use consistent ingestion destination configuration for a group/database. The binding table prevents reusing one ID with another identity; it is not a distributed rollout controller. Never delete/rewrite bindings or UPDATE intent destination IDs to bypass validation. New approved endpoints/cutoffs/senders require a new destination; old queues retain their original identity and need their original binding or a reviewed suppression decision.

Migration readiness: fresh databases and populated V1→V3 upgrades are tested in disposable PostgreSQL; local rows remain unchanged. No migration was executed against an existing Windows database. Before adopting V3 in a persistent environment, back up and validate the existing Flyway history/checksums and test the upgrade on a copy. No baseline/reset/clean command is part of this work.

### 21.5 Local startup and packaged execution

Use the existing Docker Notification/Kafka/Mailpit commands in section 20.6; no developer stack was deployed by these tests. Prepare the private file only if absent:

```powershell
$local='services/notification-service/src/main/resources/application-local.properties'
if (-not (Test-Path -LiteralPath $local)) {
    Copy-Item -LiteralPath 'services/notification-service/src/main/resources/application-local.example.properties' -Destination $local
}
# Supply NOTIFICATION_DB_PASSWORD securely, or edit only the ignored private copy.
mvn -pl services/notification-service spring-boot:run '-Dspring-boot.run.profiles=local'
```

In IntelliJ, run `NotificationServiceApplication` with active profile `local`; use the private file/environment for local credentials. Leave consumer/contact/delivery disabled until the intended Kafka/Auth/Mailpit services are ready; enable only the required existing flags. Real SMTP remains disabled. Keep the stable consumer group; do not reset offsets.

A packaged JAR intentionally has no private local file. `--spring.profiles.active=local` alone cannot recover excluded credentials. Mount/load an operator-owned external `application-local.properties` with `--spring.config.additional-location=file:/secure/config/application-local.properties`, or supply all required environment values. On Windows use the corresponding absolute `file:C:/...` path. Without `local`, provide the datasource and intended optional client endpoints explicitly.

Real SMTP configuration stays separate: do not combine its external file with local Mailpit overrides or copy live secrets into resources. The real example keeps activation and delivery disabled and is not auto-imported. No command here activates a live provider. Stop delivery with `NOTIFICATION_DELIVERY_ENABLED=false` or stop the process while retaining queues/bindings. Do not convert real UNKNOWN work into Mailpit work as rollback.

### 21.6 Automated verification and precise scope

Initial Phase 7 full Notification verification completed with **178 unit + 122 integration = 300 passed**, zero failures/errors/skips. Those tests were rerun after local-profile alignment; the current final count is recorded below after XML inspection. Targeted startup/profile verification added **7 actual integration cases** and passed with 35 existing configuration unit cases.

Current full Notification command:

```powershell
mvn -pl services/notification-service -am clean verify
```

On a fresh checkout, first build the actual cross-service application classpaths as documented in section 20.5. This remains build preparation, not test evidence. No production/shared Auth/Booking/Payment code changed, so their old Phase 6 suite totals are historical; they are not claimed newly rerun here. The full Notification suite still starts the actual producer/Auth applications in the 15-case publisher-to-Mailpit pipeline regression.

**Current final local-profile regression: BUILD SUCCESS**, completed **2026-12-02 19:45:03 Asia/Amman**, elapsed **03:22**. Surefire/Failsafe XML were inspected:

| Current Notification verification | Tests | Failures | Errors | Skipped/disabled |
|---|---:|---:|---:|---:|
| Surefire unit/configuration | 178 | 0 | 0 | 0 |
| Failsafe integration | 129 | 0 | 0 | 0 |
| **Total** | **307** | **0** | **0** | **0** |

The 129 integration tests comprise existing Phase 1–6 suites **94**, `RealSmtpDeliveryIT` **28**, and `NotificationLocalProfileIT` **7**. The 178 unit cases include the existing suites, 38 real-SMTP configuration cases and 7 real TLS/AUTH cases. No live-provider test was executed or counted. [Final log](../../services/notification-service/target/profile-alignment-verify.log) and each `target/*-reports/TEST-*.xml` are regenerated evidence, not committed documentation. All tests used disposable databases and controlled loopback/Mailpit SMTP; no existing Windows database was changed.

New evidence:

- `RealSmtpConfigurationTest`: fail-closed activation/destination/sender/allowlist/cutoff/auth/TLS/credential/trust/debug combinations; valid configurations perform no SMTP I/O during startup.
- `RealSmtpTlsTest`: real loopback STARTTLS and implicit TLS handshakes/AUTH, confirmed DATA ACK, wrong credentials, absent STARTTLS, hostname mismatch, untrusted certificate and lost DATA reply.
- `ControlledTlsSmtpServer`: local protocol fixture with ephemeral keytool-generated certificate. Tests trust **only** that certificate through a temporary test SSLContext, restore the original afterward and delete temporary material. No trust-all manager, public provider or real credential is used.
- `RealSmtpDeliveryIT`: actual Kafka + PostgreSQL + controlled TLS/SMTP, all five contracts, exact allowlist, frozen retry snapshot, destination switching/isolation, delayed/historical events, nanosecond rounding boundary, restart, unknown outcomes, concurrent binding registration, changed binding rejection and explicit real-destination manual review.
- `NotificationLocalProfileIT`: actual HTTP startup with/without local via real ConfigData loading of safe public templates, unavailable optional services/default-disabled components, refusal of remote/real SMTP under local settings, no guessed datasource, and JAR exclusion of private local settings. It never reads a developer's private file and works when that ignored file is absent on a fresh checkout.
- Existing local Mailpit, Kafka commit/ACK/dedup, fencing, retry exhaustion and financial/producer-boundary integration tests remain present. Applied migration checks and populated upgrade assertions were updated only to expect additive V3.

`UNKNOWN_REVIEW.sql` retains its local default and now accepts an explicit `-v destination_id=real-smtp-...` for a registered real binding. Wrong destination/SENDING/stale reviewed timestamp cannot be overwritten. Operator/evidence audit and immutable snapshot remain. A real-destination UNKNOWN suppression is tested with actual psql. Stop all old workers/network operations before manual retry; the database cannot prove external quiescence.

### 21.7 Provider/domain readiness — not performed or certified here

`sender-verified=true` is an operational attestation after provider identity/domain approval, not automatic verification. Provider selection, account permissions, credentials and sender approval still require explicit authorization. Confirm the provider accepts the configured envelope/header sender and requested stable Message-ID; provider acceptance, Gmail receipt and mailbox delivery are separate observations.

For domain ownership/DNS, follow the chosen provider's exact records and verify effective results:

- **SPF:** authorize the sending provider for the relevant sending domain; include the legitimate senders.
- **DKIM:** enable provider signing and publish its selector/key records. Verify signing on the received headers.
- **DMARC:** configure domain policy/reporting and verify alignment of the visible From domain with authenticated SPF or DKIM. SMTP AUTH/TLS alone is not DMARC proof.
- Gmail's documented sender guidelines require TLS and domain authentication, with stronger requirements for bulk senders. Review the current [Google email sender guidelines](https://support.google.com/mail/answer/81126?hl=en) together with the provider's domain-verification instructions; no DNS change or validation is claimed by this implementation.

Before an approved live test: agree on the exact owned recipient, sender/provider, fixed cutoff/destination and a small send budget; inspect eligible queue counts; supply secrets externally; verify TLS/auth/domain prerequisites; activate only after explicit approval. Record provider acceptance and committed SENT, inspect received headers/spam placement, then disable sending again. No live test is shipped as a silently disabled JUnit success or executed with guessed credentials.

This is transport/configuration readiness, not full production deployment certification. Known limitations remain: no exactly-once SMTP, delivered/read/bounce guarantee, automatic UNKNOWN retry, retention cleanup, adaptive provider throttling or broad reconciliation. There is no automatic send-count budget; an approved controlled operation requires an explicit operator budget and shutdown/inspection steps. Mixed destination configuration across replicas is not an automated rollout. Public delivery/DNS behavior, provider-specific account policy, quotas and Message-ID preservation still need live verification.

**Conclusion:** implementation and isolated verification can be reviewed independently of the intentionally unperformed live-provider gate. Do not claim Sprint 7 fully closed or production SMTP activated based on local TLS/Mailpit tests.

### 21.8 Exact Phase 7 file manifest, including the local-profile clarification

All paths below are under `services/notification-service/` unless stated otherwise. Previous local changes and user archives were preserved.

| Area | Exact files / reason |
|---|---|
| Configuration | `src/main/java/com/project/notificationservice/config/NotificationSmtpProperties.java` (new redacted policy settings); `NotificationDestinationConfiguration.java` (new short binding initialization); `NotificationFoundationConfiguration.java` (same bounds + effective transport validation); `NotificationProperties.java` (explicit default mode); `NotificationKafkaConfiguration.java` (startup binding dependency only) |
| Delivery | `src/main/java/com/project/notificationservice/delivery/NotificationDeliveryPolicy.java` (new shared narrow safety checks); `NotificationDeliveryWorker.java` (pre-network suppression checks); `delivery/model/DeliveryClaim.java` (persisted destination/original event time); `delivery/store/JdbcNotificationDeliveryStore.java` (read exact original time, unchanged claim/fencing semantics) |
| SMTP rename | `src/main/java/com/project/notificationservice/delivery/smtp/MailpitSmtpSender.java` → `SmtpEmailSender.java`; same SMTP transport/result implementation, configured From and final policy guard |
| Ingestion | `src/main/java/com/project/notificationservice/service/impl/NotificationIngestionServiceImpl.java`: startup binding dependency only; domain persistence/dedup/ACK contract unchanged |
| Resources | `src/main/resources/application.properties`; new ignored `application-local.properties`; safe `application-local.example.properties`; separate safe `application-real-smtp.example.properties`; new `db/migration/V3__bind_real_smtp_destinations.sql` |
| New tests/fixtures | `src/test/java/com/project/notificationservice/RealSmtpDeliveryIT.java`, `NotificationLocalProfileIT.java`; `config/RealSmtpConfigurationTest.java`; `delivery/DeliveryTestFixtures.java`; `delivery/smtp/ControlledTlsSmtpServer.java`, `RealSmtpTlsTest.java` |
| Adapted tests | `src/test/java/com/project/notificationservice/config/NotificationFoundationConfigurationTest.java`; `NotificationFoundationIT.java`, `NotificationIngestionIT.java` (additive V3); `NotificationDeliveryIT.java`, `NotificationPipelineIT.java`, `delivery/NotificationDeliveryWorkerTest.java` (policy/claim wiring); `delivery/smtp/MailpitSmtpSenderTest.java` → `SmtpEmailSenderTest.java` |
| Canonical docs/runbook | `docs/SPRINT-7/SPRINT7_REFERENCE.md`; `docs/SPRINT-7/UNKNOWN_REVIEW.sql` |

For the **local-profile clarification alone**, exact changes are `application.properties`, the three local/real-example files (one private ignored), `NotificationLocalProfileIT.java` and this reference. `.gitignore`, parent/module POMs, production Java logic and all existing migrations were untouched during that adjustment. The private local file is not part of any commit or packaged artifact.

---

<a id="s22"></a>
## 22. Brevo Controlled First-Email Runbook — PREPARATION ONLY, 2026-12-04

**STOP gate:** no live email, provider connection or real credential validation was performed. This preparation does not authorize sending. The user's verified sender/authorized public IP/key availability are reported prerequisites, not facts inspected inside their Brevo account. Do not press a provider “send test” button, use Brevo log resend, or enable delivery before explicit approval.

### 22.1 Files and the deliberate disabled startup guard

Exact public template: [examples/brevo-review.properties](examples/brevo-review.properties). A placeholder-only external copy was created at:

```text
C:\Users\USER\AppData\Local\AirlineBooking\notification\brevo-review.properties
```

This file is outside both repository and application classpath. Existing files are never overwritten by preparation. No credentials or actual Gmail address were written. Mailpit's `application-local.properties` and its example were left unchanged.

The template specifies `REAL_SMTP`, `smtp-relay.brevo.com:587`, SMTP AUTH, mandatory STARTTLS, hostname verification, normal certificate trust, bounded timeouts and disabled startup connection testing. It reads username/password solely through `NOTIFICATION_SMTP_USERNAME` / `NOTIFICATION_SMTP_PASSWORD`. Brevo requires the **SMTP Login shown in SMTP & API** and an **SMTP key**, not the From address, guessed account email, relay hostname or API key. [Brevo SMTP setup](https://help.brevo.com/hc/en-us/articles/7924908994450-Send-transactional-emails-using-Brevo-SMTP).

Important source behavior: `REAL_SMTP` with `NOTIFICATION_REAL_SMTP_ENABLED=false` intentionally fails startup even if delivery is disabled. This is expected fail-closed behavior, not a correction to make. After configuration review, setting real-enabled true while consumer/contact/delivery stay false permits DB/readiness startup **without SMTP I/O**, and registers the immutable binding in the selected new DB. That is distinct from approval to send. We did not run that readiness stage against a persistent database.

### 22.2 Prerequisites and isolated database

- One explicitly approved personal Gmail mailbox and the ACTIVE local Auth userId whose authoritative email matches it exactly. Do not rewrite recipients or silently change an Auth account's email. Use a dedicated test account through supported Auth flows if needed.
- Verified Brevo sender from the user's account; confirmation that transactional SMTP sending is enabled, the SMTP key remains active and current outbound NAT/VPN public IP is authorized. The LAN/private Docker IP is not the outbound public identity. Brevo's authorized IP controls cover SMTP/API keys. [Brevo IP security](https://help.brevo.com/hc/en-us/articles/5740111683858-Authorize-and-block-IP-addresses-for-API-and-SMTP-security).
- A **new isolated** Notification DB, for example database `notification_brevo_review`, owner `notification_brevo_owner`, host port `15437`. No existing database/volume is reset, baselined, cleaned or repurposed. Do not point this run at Windows payment_db or the existing Mailpit Notification DB.
- Development Kafka on port 19092, with existing contract topics `booking.events.v1`/`payment.events.v1`; dedicated group `notification-brevo-review-v1`. Consumer code forces `earliest` when no committed offset exists: a new group does NOT mean new-only records. The cutoff protects old records; ingestion can still store historical inbox/intents.
- Stop/pause source producers and other test traffic during the capture window. On a shared development broker the smoke fixture is visible to other groups; use an isolated broker instead if other consumers cannot safely see a clearly synthetic event. Never publish a synthetic business fact to a production broker.

Optional future DB provisioning, only after confirming the names/port/volume are unused and approving this separate local resource. These commands were **not executed**:

```powershell
# Set NOTIFICATION_DB_PASSWORD privately first. Do not echo it or paste it into this command.
# If the container or volume already exists, STOP and review; never delete/reset it here.
$env:POSTGRES_PASSWORD=$env:NOTIFICATION_DB_PASSWORD
docker run -d --name airline-brevo-review-db-v1 --publish 127.0.0.1:15437:5432 --env POSTGRES_DB=notification_brevo_review --env POSTGRES_USER=notification_brevo_owner --env POSTGRES_PASSWORD --volume airline_brevo_review_pg_v1:/var/lib/postgresql/data postgres:17.12-alpine3.23
Remove-Item Env:POSTGRES_PASSWORD
```

Flyway creates Notification V1/V2/V3 only on this fresh selected DB. V3 pins destination `real-smtp-brevo-gmail-review-v1` to endpoint, STARTTLS, sender and exact UTC cutoff. Choose and record the cutoff **once at configuration review**, shortly before the intended fresh event. Never compute it at each startup. Do not use the earlier unit-test date as the live cutoff. Wrong initial bindings require a newly reviewed destination/new isolated setup, not editing a binding or promoting old intents.

### 22.3 Exact IntelliJ configuration — review state

Create a separate, **unshared** Spring Boot Run Configuration:

| Field | Value |
|---|---|
| Name | `Notification — Brevo REVIEW — NO SEND` |
| Main class/module | `com.project.notificationservice.NotificationServiceApplication` / notification-service |
| JDK | repository Java 17 |
| Working directory | repository root |
| Active profiles | `brevo-review`; do not use `local` (it overrides Mailpit transport settings). This label has no packaged provider configuration; the explicit external file supplies it. |
| Program arguments | `--spring.profiles.active=brevo-review --spring.config.additional-location="file:C:/Users/USER/AppData/Local/AirlineBooking/notification/brevo-review.properties" --notification.consumer.enabled=false --notification.contact.enabled=false --notification.delivery.enabled=false` |
| Store as project file | disabled; never share secret-bearing run configurations |

Provide these environment variables privately in the IDE/process environment; do not put secrets into VM options/program arguments, screenshots or reports:

```text
NOTIFICATION_DB_URL=jdbc:postgresql://127.0.0.1:15437/notification_brevo_review
NOTIFICATION_DB_USERNAME=notification_brevo_owner
NOTIFICATION_DB_PASSWORD=<private password for ONLY the new DB>
NOTIFICATION_SMTP_USERNAME=<Brevo SMTP Login field>
NOTIFICATION_SMTP_PASSWORD=<Brevo SMTP Key, NOT API key>
NOTIFICATION_SMTP_FROM=<exact already-verified sender mailbox>
NOTIFICATION_SMTP_SENDER_VERIFIED=true
NOTIFICATION_REAL_RECIPIENT_ALLOWLIST=<one approved Gmail mailbox, exact case/string>
NOTIFICATION_EMAIL_NOT_BEFORE=<fixed reviewed ISO UTC timestamp ending Z>
NOTIFICATION_REAL_SMTP_ENABLED=false
NOTIFICATION_CONSUMER_ENABLED=false
NOTIFICATION_CONTACT_ENABLED=false
NOTIFICATION_DELIVERY_ENABLED=false
KAFKA_BOOTSTRAP_SERVERS=127.0.0.1:19092
NOTIFICATION_AUTH_URL=http://127.0.0.1:7171
NOTIFICATION_AUTH_JWT_SECRET=<matching Auth SERVICE key, only needed when contact enabled>
```

The config-review run with real-enabled false must be rejected. Do not “fix” it by removing guards. Only after configuration review may the readiness flag become true, retaining all three pinned false program arguments. Check the datasource before running: startup can migrate/register metadata in the selected DB, even though it does not contact SMTP. No real key validity, DNS, TLS handshake or provider permissions are proven by this readiness run.

The group/destination are fixed in the external file. The controlled template uses `max-attempts=1`; it limits attempts per intent, **not** total messages. There is no built-in one-email budget. The capture/freeze/inspect sequence below is required to bound the first operation.

### 22.4 AFTER explicit approval: one fresh transport-smoke event

**Not executed.** This is Kafka → Notification → Auth → SMTP → Brevo → Gmail, with a synthetic BookingCancelled envelope. It does not cancel a Booking and does not exercise Stripe/Outbox creation. Do not add test fields: the validator requires the exact existing contract. Full Booking/Stripe business E2E remains a later separate operation and may legitimately generate several emails.

1. Confirm approval for this exact recipient/sender/destination/cutoff and a one-message budget. Use the isolated DB/group, quiet development producers, and no competing delivery instances. Leave delivery false.
2. Capture stage: real-enabled true, consumer true, contact/delivery false. Change/remove ONLY the consumer-false program argument for this stage. Wait for catch-up; monitor quarantine/inbox and committed offsets. Old Mailpit database rows are never imported; pre-cutoff Kafka records will later be SKIPPED by the worker before Auth/SMTP.
3. Generate **once** in PowerShell after the fixed cutoff (set `testUserId` locally to the designated ACTIVE Auth UUID, not a secret):

```powershell
$testUserId='<UUID OF APPROVED ACTIVE AUTH TEST USER>'
$bookingId=[guid]::NewGuid().ToString()
$eventId=[guid]::NewGuid().ToString()
$event=[ordered]@{eventId=$eventId;eventType='BookingCancelled';schemaVersion=1;producer='booking-service';aggregateType='BOOKING';aggregateId=$bookingId;occurredAt=[DateTime]::UtcNow.ToString('o');payload=[ordered]@{bookingId=$bookingId;userId=$testUserId}}
$json=$event|ConvertTo-Json -Depth 4 -Compress
"$bookingId|$json" | docker compose -f infra/dev/compose.yml exec -T kafka /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 --topic booking.events.v1 --property parse.key=true --property 'key.separator=|'
# Retain eventId privately for correlation. Never generate another ID as an uncertain-send retry.
```

4. Wait for that event's committed inbox + one PENDING intent with destination `real-smtp-brevo-gmail-review-v1`. Then **stop the app** and restart readiness with consumer false and delivery false, freezing input. Do not change the group/offsets or destination to do this.
5. Read-only inspection against ONLY the new DB:

```sql
SELECT n.notification_id,n.event_id,n.destination_id,n.status,n.message_id,n.attempt_count,
       e.semantic_envelope->>'occurredAt' AS exact_event_time,n.user_id
FROM email_notifications n JOIN consumed_events e USING(event_id)
ORDER BY n.created_at;
SELECT status,count(*) FROM email_notifications GROUP BY status;
SELECT reason_code,count(*) FROM rejected_messages GROUP BY reason_code;
```

Require exactly **one** fresh eligible candidate, belonging to the designated test user, with the captured eventId; all other rows must be older than cutoff and unprepared. Inspect exact original time, including the boundary microsecond, not merely rounded occurred_at. Verify the user's Auth email equals the allowlist using the existing SERVICE contact endpoint with a privately minted valid service token; no JWT in terminal/log output. If there is unexpected fresh work, UNKNOWN/SENDING or a mismatching account: STOP, do not enable delivery. Do not reset a DB to obtain a clean result. A large historical backlog also delays a batch-size-one worker; choose a fresh isolated development broker if necessary.

6. Only under the explicit send approval, launch the send stage with consumer **false**, contact true and delivery true (replace their pinned false program arguments intentionally), correct Auth SERVICE key and max-attempts 1. No new ingestion can race this frozen queue. Watch the single intent; stop delivery/process after its terminal result. Historical rows can become SKIPPED, never real emails. Do not enable both consumer and delivery while relying on a one-message budget.
7. Inspect Brevo **Transactional → Logs** by recipient, sender, time, subject and Message-ID. Save the Brevo provider ID plus the original durable Message-ID if Brevo normalizes it; check the event history. In Gmail inspect Inbox/Spam and **Show original** for From, To, Message-ID and authentication results. SMTP acceptance/SENT is not a delivered/read guarantee. [Brevo log inspection](https://help.brevo.com/hc/en-us/articles/360021533839-Manage-your-transactional-logs-and-email-previews).

### 22.5 Outcomes / troubleshooting

| Observation | Application expectation / safe response |
|---|---|
| SMTP final ACK + result commit | SENT, one stable Message-ID, cleared ownership. Compare Brevo history and Gmail; do not resend just because Inbox is delayed. |
| `535` auth failure | FAILED / SMTP_REJECTED before DATA. Check exact SMTP Login and SMTP key, key status and accidental whitespace. Do not use API/account-login guesses. |
| Sender/account not authorized | Verify exact From against Brevo sender list and transactional-account activation; inspect provider evidence. A provider rejection is classified by its actual SMTP phase/reply; do not assume every issue has the same code. |
| IP/security block | Check Brevo security logs against current public egress IP, including VPN/NAT changes. Do not disable security controls to bypass a mismatch. |
| TLS/certificate/hostname/STARTTLS failure | No insecure fallback or trust-all. Check port 587, STARTTLS required, JVM truststore, local clock and intercepting proxy. Connection-stage failures are known-unsent; max-attempts 1 can leave FAILED. |
| Allowlist/account/cutoff rejection | SKIPPED with safe reason (or FAILED for contact error). No replacement recipient. Fix/review the cause; don't change event identities/destination to force delivery. |
| Lost ACK, timeout after DATA, or DB failure after SMTP | UNKNOWN, or SENDING until lease recovery to UNKNOWN; do not blindly rerun/send a new ID or click Brevo Resend. Stop all workers, inspect Brevo evidence, and use UNKNOWN_REVIEW.sql with explicit real destination and reviewed updated_at only after manual resolution. |
| Delivered/bounced/blocked reported after SENT | Provider delivery outcome; current application does not ingest bounce events or change financial state. Investigate in Brevo/Gmail without inventing exactly-once guarantees. |

Brevo documents `535` as authentication failure and identifies unverified senders/account activation as distinct troubleshooting checks. [Official SMTP troubleshooting](https://help.brevo.com/hc/en-us/articles/115000188150-Troubleshooting-Issues-with-Brevo-SMTP). Only a later approved live operation can establish actual key validity, provider authorization, DNS/SPF/DKIM/DMARC results and Gmail receipt; those were not tested here.

### 22.6 Actual preparation evidence

Source/configuration review covered all requested files and V3. No genuine production-code correction was needed. Existing local profiles and migrations remained unchanged. New test `BrevoReviewConfigurationTest` loads the exact public template with fake values and no DataSource/SMTP sender, covering default rejection, opt-in readiness and unsafe overrides. Existing loopback SMTP tests cover protocol/auth/TLS failures without Brevo access.

Executed 2026-12-04: `mvn -pl services/notification-service -am test '-Dtest=BrevoReviewConfigurationTest,RealSmtpConfigurationTest,RealSmtpTlsTest,SmtpEmailSenderTest' '-Dsurefire.failIfNoSpecifiedTests=false'` → **64 passed, 0 failures/errors/skips** (10 + 38 + 7 + 9). This is a targeted new run, **not a new full integration-suite execution**. Prior 307 full-suite evidence remains historical. No live startup, persistent DB creation, actual Brevo authentication/send or provider-console check was performed.

Changes: this canonical runbook; `docs/SPRINT-7/examples/brevo-review.properties`; `src/test/java/com/project/notificationservice/config/BrevoReviewConfigurationTest.java`; and the external placeholder-only copy. No commit/push. **Stop here and obtain explicit first-email approval before entering the send stage.**

### 19.7 Service interface convention follow-up

حسب طلب المستخدم، فُصلت خدمة ingestion إلى `NotificationIngestionService` interface و`NotificationIngestionServiceImpl` داخل `service/impl`، كما في الخدمات الأخرى. بقي listener محقونًا بالـinterface، وانتقلت SQL وtransaction annotations كما هي إلى implementation دون تعديل المنطق أو schema. اختبار committed-before-ACK يفحص أيضًا أن الـinjected service هي Spring AOP proxy وأن target هي implementation الفعلية. هذه قاعدة للخدمات القادمة أيضًا، وليست بدء Phase 3.

أُعيد تشغيل `mvn -pl services/notification-service -am verify` بعد الفصل: **101 passed (56 unit + 45 integration)، صفر failures/errors/skips**، بما فيها PostgreSQL/Kafka rollback وactual offset/restart tests. لم تتغير migrations أو business behavior؛ لا Phase 3 أو commit/push.




##############  Stripe CLI COMMAND  ########

stripe listen --events "checkout.session.completed,checkout.session.expired" --forward-to http://localhost:7174/api/webhooks/stripe

<a id="s23"></a>
## 23. Controlled Live Verification and Frontend Handoff — 2026-12-06

This section supersedes earlier **preparation-only** status statements. It records development evidence, not a production deployment or an end-to-end exactly-once guarantee.

### 23.1 Real SMTP and immutable destinations

Explicitly approved tests preserved previous FAILED and SENT notifications and destination rows. Brevo authenticated and accepted controlled messages on mobile data using `2525` + STARTTLS. On the original home network, `2525` reached the banner but timed out at pre-TLS EHLO; `465` completed implicit TLSv1.3, normal JVM certificate-chain/hostname validation, EHLO and authentication.

The separate immutable destination `real-smtp-brevo-gmail-review-465-v1` binds port `465` and `IMPLICIT_TLS`. Existing `587` and `2525` destinations were not rebound. Controlled worker execution verified the committed recipient/content/Message-ID snapshot and SENDING row from an independent connection before calling the existing SMTP sender. One attempt produced SENT / SMTP_ACCEPTED; the user confirmed Gmail receipt. Connection-only failures were not reset or silently retried.

Private configuration remains at `services/notification-service/config/brevo-review.properties`, ignored by Git and outside packaged resources. Private `application-local.properties`, IDE settings, generated diagnostics and service ZIP archives are also excluded. Public examples use placeholders and keep activation disabled. Never copy SMTP/JWT/Stripe credentials into tracked examples, documents or frontend bundles.

### 23.2 Actual Swagger → Stripe Sandbox → Gmail

This was an actual business flow, distinct from earlier synthetic Outbox fixtures:

1. The user created a Booking and initiated hosted Stripe Checkout through the existing APIs.
2. Stripe Sandbox reported a paid Checkout for **250 USD**.
3. The first webhook forwarding command mistakenly used `/api/webhooks/stripestripe`; Spring Security returned 401 before inbox registration. Payment remained PENDING and Booking PAYMENT_PENDING, with no corresponding Outbox events.
4. The user corrected the listener to `/api/webhooks/stripe` and resent the **same** existing event, without making another payment.
5. The inbox became PROCESSED; Payment and PaymentAttempt became SUCCEEDED; synchronous Booking confirmation became CONFIRMED. Refund remained NOT_STARTED.
6. Exactly one PaymentSucceeded and one BookingConfirmed Outbox row became PUBLISHED. Notification persisted two corresponding inbox entries/intents, with Kafka group lag zero.
7. Both intents became SENT / SMTP_ACCEPTED with `attempt_count=1`, destination `real-smtp-brevo-gmail-review-465-v1`, and the expected allowlisted Auth recipient. The user confirmed receiving both emails in Gmail.

Correlation evidence, without secrets or recipient addresses:

| Record | Identifier |
|---|---|
| Booking | `82aa7676-0967-432b-af8a-fec4ec2d16e9` |
| Payment | `30629656-7511-455d-896e-d86f3e95d00f` |
| Original Stripe event | `evt_1UjRlYDMK7TQCRelTPDCW3Gf` |
| PaymentSucceeded event | `aa10f4da-c967-4846-87ed-caf546999cde` |
| BookingConfirmed event | `20af37b7-6cb5-49ff-9503-91687f3a9341` |
| Payment email intent | `40229a6f-5e8d-4ff8-b0da-d5029c83192b` |
| Booking email intent | `4d6e1dc9-fdc1-43ce-945f-adf64851b976` |

Correct local listener, using the same Stripe Sandbox as Payment:

```powershell
stripe listen --events "checkout.session.completed,checkout.session.expired" --forward-to http://localhost:7174/api/webhooks/stripe
```

The listener's signing secret must match private `stripe.webhook-secret`. To recover a failed local forwarding attempt, first inspect the original Payment/Booking state and deadline, then explicitly resend the existing event using `stripe events resend <existing_event_id>`. Do not create another payment or use an unrelated `stripe trigger` fixture as a replacement. Late verified payment may correctly lead to technical refund if Booking definitively rejects confirmation.

### 23.3 Local state and remaining limits

- Canonical Windows `payment_db` was initialized separately under explicit reset approval with Flyway V1/V2 and passed Hibernate validation and `200 UP`. Temporary rehearsal databases were subsequently removed under separate approval; backups were retained outside PostgreSQL/Git. Earlier adoption warnings describe the earlier round, not this machine's latest state.
- Notification's isolated real-provider database is `notification_brevo_review`, with Flyway V1/V2/V3. Local Mailpit uses its separate configuration/destination; no backlog was promoted or database reset to obtain a send result.
- Shared publisher/consumer/delivery defaults remain disabled. Development-only publisher opt-ins are in private Booking/Payment local profiles; the user's private Brevo IntelliJ run configuration explicitly enables consumer/contact/delivery for manual E2E. These private opt-ins are not portable repository defaults.
- Gmail receipt is user-confirmed evidence for these test messages. SMTP acceptance alone does not prove delivery, and the application does not ingest bounce/open events. No complete SPF/DKIM/DMARC deployment audit, broad SMTP rollout, automatic UNKNOWN retry, retention worker or new reconciliation subsystem is claimed.
- Next work is a separate **Frontend MVP** using existing APIs. Backend Sprint 8 remains Redis, followed by Seat Management, Pricing, Flight Search/Read Model, Ancillaries, and Observability/Resilience. Preserve the existing Booking/Payment event contracts and financial state machines.

### 23.4 Release credential hygiene

The release audit removed a pre-existing hardcoded Auth bootstrap-admin password and credential logging. Fresh-database administrator creation now requires `AUTH_BOOTSTRAP_ADMIN_PASSWORD` (bound to `auth.bootstrap.admin.password`); when unset, bootstrap is skipped. Existing accounts are never reset or changed. Unit tests cover disabled bootstrap, explicit password encoding without logging, and preserving an existing administrator. Configure this value only through private local settings/environment when intentionally initializing a new environment.

Removing a historical hardcoded default does not change an existing administrator's password or rewrite previously published Git history. If an existing account still uses that old default, change it through the normal authenticated account flow before exposing the service beyond local development.
