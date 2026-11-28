# Sprint 6 — Canonical Technical Reference | المرجع التقني الشامل

## English Executive Summary

Sprint 6 adds **Transactional Outbox and at-least-once Kafka publication** to Booking and Payment. PostgreSQL remains authoritative for domain/financial state. Each supported state transition and its Outbox INSERT commit in the **same local transaction**. Separate publisher workers claim committed rows, send outside DB transactions, and record confirmed Kafka ACKs through fenced updates.

Implemented events: **BookingConfirmed, BookingExpired, BookingCancelled, PaymentSucceeded, PaymentRefunded**. Booking events use `booking.events.v1` / `bookingId`; Payment events use `payment.events.v1` / `paymentId`. Financial truth still comes from verified Stripe results, and **Payment → Booking confirmation and Booking → Flight inventory commands remain synchronous**.

The publisher uses bounded PostgreSQL `FOR UPDATE SKIP LOCKED` claims, PROCESSING leases, fresh per-claim `lockToken`, expired-lease recovery, per-aggregate head-of-line blocking, bounded ACK waits, durable backoff and opt-in scheduling. Kafka ACK followed by DB failure may cause redelivery with the **same durable eventId**. Producer idempotence is not end-to-end exactly once. DB fencing cannot retract a stale network request already in flight.

Financial safeguards include one canonical successful PaymentAttempt, no extra logical success event on replay, full technical refund only for definitive Booking rejection, and PaymentRefunded only for verified Stripe `succeeded`. Unresolved refunds retain provider identity and use reads on retry, never blind creation of a second refund. Concurrent duplicate webhooks return **503 while PROCESSING**, without mutating the owner; completed duplicates return **200**.

The recorded final verification is **419 passed, 1 pre-existing skipped smoke test, zero failures/errors**. This documentation round inspected existing execution evidence; it did **not rerun Maven**. The existing Windows `payment_db` has **not been baselined or migrated by this work**. Its adoption is a separate approved operation, not a prerequisite for isolated publisher verification.

Notification consumers, domain recovery workers, Outbox retention, DLQ and production HA are **not implemented**. Sprint 7 must add consumer-side idempotency and independent notification processing without taking ownership of financial or inventory truth.

> **Authority / نطاق المرجع:** هذا الملف هو المرجع المعماري والتنفيذي الوحيد لـSprint 6، ومبني على المصدر الحالي، لا على أسماء المراحل القديمة. يحل محل `SPRINT6_WORKING_DESIGN (2).md` و`SPRINT6_WORKING_DESIGN_REV2.md`. [Failure Matrix](SPRINT6_FAILURE_MATRIX.md)، [Validation Evidence](SPRINT6_VALIDATION.md)، [Payment DB Adoption](PAYMENT_DATABASE_ADOPTION.md)، [Payment foundation notes](../../services/payment-service/PAYMENT_OUTBOX.md)، و[Local Operations](../../infra/dev/README.md) مراجع مساندة وليست تصاميم منافسة.

## Reading Map | خريطة القراءة

1. [Big Picture](#s01)
2. [Architecture](#s02)
3. [Booking Lifecycle](#s03)
4. [Payment Lifecycle](#s04)
5. [Refund Lifecycle](#s05)
6. [Transactional Outbox](#s06)
7. [Kafka Publisher](#s07)
8. [Event Contracts](#s08)
9. [Database + Flyway](#s09)
10. [Concurrency](#s10)
11. [Failure Scenarios](#s11)
12. [Testing](#s12)
13. [Local Operations](#s13)
14. [Decisions + Known Limitations](#s14)
15. [Sprint 7 Handoff](#s15)

للقراءة الأولى: اتبع السيناريوهات من 3 إلى 5، ثم اقرأ حدود المعاملات في 6 و7. عند incident، ابدأ من 11 و13. أسماء الكلاسات مرتبطة بملفاتها الفعلية؛ جذور المسارات وخريطة المصدر موجودة في نهاية المرجع.

<a id="s01"></a>
## 1. Big Picture | لماذا Kafka + Outbox؟

المشكلة التي حلّها Sprint 6 هي **dual write**: إذا حفظنا `CONFIRMED` في PostgreSQL ثم تعطلت العملية قبل إرسال Kafka، سيبقى الحجز مؤكدًا دون حدث. وإذا أرسلنا Kafka أولًا ثم فشل COMMIT، سيصل حدث عن حقيقة لم تُحفظ. وجود `@Transactional` حول Java method لا يجعل PostgreSQL وKafka معاملة واحدة.

الحل أن نخزّن **حقيقة المجال + نية نشرها** داخل قاعدة الخدمة وبنفس المعاملة. إذا التزم التغيير، تبقى نية النشر قابلة للاستعادة حتى لو Kafka غير متاحة. وإذا فشل الحفظ، لا يظهر انتقال مالي جديد دون حدثه. الـPublisher ينقل الحقيقة المحفوظة لاحقًا؛ لا يعيد اتخاذ القرار التجاري.

| نوع المسار | الغاية | أمثلة فعلية |
|---|---|---|
| SYNC correctness command | طلب قرار أو أثر خارجي يلزم معرفة نتيجته | `Flight.reserveSeats/releaseSeats`، `Booking.startPayment/confirmPayment`، Stripe Checkout/Refund |
| Local atomic state change | حفظ حالة وحدث يصفها | `Payment SUCCEEDED + PaymentSucceeded`، `Booking EXPIRED + BookingExpired` |
| ASYNC fact propagation | إيصال حقيقة ملتزمة إلى أنظمة مستقلة | Publisher → Kafka؛ Notification مستقبلًا |

Kafka لا تمنحنا معرفة أن المقاعد حُررت، ولا أن Stripe أعادت المال، ولا أن Booking قبلت الدفع. هذه النتائج تُثبت بمساراتها الحالية قبل إنشاء الحدث الموافق. ولذلك لم نستبدل REST بـKafka ولم نبنِ state machine مالية جديدة.

**الفرق بين الضمانتين:** يوجد event منطقي واحد لكل انتقال مدعوم عبر حراسة المجال وdeduplication. لكن قد توجد **عدة Kafka records لنفس eventId** بسبب at-least-once delivery. هذا لا يعني وجود دفعتين أو Refundين.

### Implemented milestones

| الجزء | الحالة الفعلية |
|---|---|
| Booking phases 0–2 | Foundation، Writer، contracts |
| Booking phase 3 | BookingConfirmed atomicity |
| Booking phase 4 | BookingExpired atomicity |
| Booking phase 5 | BookingCancelled atomicity |
| Booking phase 6 | Store + Worker + Scheduler + real Kafka tests |
| Payment | Flyway foundation + financial atomicity + webhook 503 fix + Publisher |
| Windows Payment DB adoption | إجراء منفصل؛ لم يُنفّذ |
| Notification / Sprint 7 | غير منفّذ؛ عقد التسليم موضح في القسم 15 |

<a id="s02"></a>
## 2. Architecture | من يملك كل حقيقة؟

```mermaid
flowchart LR
    U[Customer / Frontend] --> G[API Gateway]
    G --> B[Booking Service]
    G --> P[Payment Service]
    B -->|SYNC reserve / release| F[Flight Service]
    F --> FD[(Flight DB)]
    P -->|SYNC start-payment / confirm| B
    P -->|SYNC Checkout / Refund / GET| S[Stripe]
    S -->|Signed Checkout webhooks| P
    B --> BD[(Booking DB: bookings + outbox_events)]
    P --> PD[(Payment DB: payments + attempts + inbox + outbox_events)]
    BD --> BW[Booking Outbox Publisher]
    PD --> PW[Payment Outbox Publisher]
    BW -->|bookingId key| BT[Kafka: booking.events.v1]
    PW -->|paymentId key| PT[Kafka: payment.events.v1]
    BT -. future consumer .-> N[Notification Service: NOT implemented]
    PT -. future consumer .-> N
```

- **Flight** تملك inventory؛ Booking تخزّن snapshot الحجز ولا تصبح مالكة لحقيقة المقاعد.
- **Booking** تملك صلاحية الحجز، حالته، المالك، السعر الملتقط وeffective deadline.
- **Payment** تملك snapshot ماليًا ثابتًا وPaymentAttempts ونتيجة مزامنة Booking وتعويض Refund التقني.
- **Stripe** مصدر النتيجة الخارجية للدفع والـRefund. نجاح frontend redirect ليس دليل نجاح مالي.
- **كل Outbox** تتبع قاعدة خدمتها. لا يوجد Publisher يقرأ قاعدتي Booking وPayment معًا.
- **Auth/Gateway** سياق دخول الهوية والتوجيه؛ لم يصبحا طرفًا في معاملة Outbox. المسار الداخلي إلى Booking محمي بـSERVICE identity باسم `payment-service` في [InternalBookingPaymentController][b-internal].

### Happy-path sequence: from payment initiation to committed facts

```mermaid
sequenceDiagram
    participant C as Customer
    participant P as Payment Service
    participant B as Booking Service
    participant S as Stripe
    participant K as Independent Publishers / Kafka
    Note over B: Existing Booking is PENDING
    C->>P: POST /api/payments + Idempotency-Key
    P->>P: TX claimIdempotency + COMMIT
    P->>B: POST /internal/bookings/{id}/start-payment
    B->>B: TX PENDING -> PAYMENT_PENDING + deadline + COMMIT
    B-->>P: Authoritative amount / currency / expiresAt
    P->>P: TX getOrCreatePayment + COMMIT
    P->>P: TX claimAttemptForInitiation -> INITIALIZING + COMMIT
    P->>S: Create Checkout (outside DB TX)
    S-->>P: Session identifiers / redirect URL
    P->>P: TX markAttemptOpen + COMMIT
    P-->>C: Checkout response
    S->>P: Signed checkout.session.completed, paid
    P->>P: Verify signature; TX inbox register + COMMIT; TX claim + COMMIT
    P->>P: TX Attempt SUCCEEDED + canonical Payment SUCCEEDED + PaymentSucceeded INSERT + COMMIT
    P->>B: POST /internal/bookings/{id}/payments/{paymentId}/confirm
    B->>B: TX confirmation CAS + BookingConfirmed INSERT + COMMIT
    B-->>P: Confirmed
    P->>P: TX markBookingConfirmed + COMMIT
    P->>P: TX inbox PROCESSED + COMMIT
    Note over P,K: Each publisher may send its committed fact independently
```

هذا الرسم لا يفرض ترتيبًا بين topicَي Booking وPayment: قد تنشر Payment حدثها قبل اكتمال REST، وقد تصل `BookingConfirmed` للمستهلك قبل `PaymentSucceeded` بسبب اختلاف الناشرين والـtopics. الترتيب الداخلي لنفس aggregate مختلف عن ترتيب عالمي بين الخدمات.

<a id="s03"></a>
## 3. Booking Lifecycle | حجز المقعد ثم تأكيده أو إنهاؤه

المصدر الأساسي: [BookingServiceImpl][b-service]، [BookingTransactionServiceImpl][b-tx]، [BookingRepository][b-repo] و[BookingStatus][b-status]. الـorchestration لا تجمع REST داخل transaction؛ methods الحفظ المنفصلة تستخدم `REQUIRES_NEW` كي يحصل COMMIT قبل الشبكة.

```mermaid
stateDiagram-v2
    [*] --> IN_PROGRESS: durable creation claim
    IN_PROGRESS --> PENDING: reserve succeeded + local finalize
    IN_PROGRESS --> FAILED: unresolved reserve / failed compensation
    IN_PROGRESS --> [*]: definitive rejection or verified compensation + delete claim
    PENDING --> PAYMENT_PENDING: first valid startPaymentWindow
    PENDING --> CANCELLING: user cancellation wins CAS
    CANCELLING --> CANCELLED: release ACK + completeCancellation + Outbox
    PENDING --> EXPIRING: expiry claim
    PAYMENT_PENDING --> EXPIRING: expiry claim
    EXPIRING --> EXPIRED: release ACK + completeExpiry + Outbox
    PAYMENT_PENDING --> CONFIRMED: valid-window confirmPayment + Outbox
```

`COMPENSATION_FAILED` موجودة في enum، لكن مسار `handleFinalizeFailure()` الحالي يحفظ `FAILED` عندما تعويض التحرير غير محسوم؛ لا نرسم انتقالًا أو recovery تلقائيًا لهذه القيمة لمجرد وجودها في enum. والحالات الوسيطة `EXPIRING/CANCELLING` ليست Outbox PROCESSING وليست لها publisher lease.

### Scenario B1 — Create Booking and reserve inventory

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | `POST /api/bookings` مع CUSTOMER identity و`Idempotency-Key` |
| Preconditions | request صالح؛ fingerprint مطابق إذا أُعيد استخدام المفتاح؛ unique `(userId,idempotencyKey)` |
| Classes / methods | `BookingController.createBooking` → `BookingServiceImpl.createBooking` → `BookingTransactionServiceImpl.createClaim/finalizeBooking`؛ `FlightClient.reserveSeats` عبر [FeignFlightClient][b-flight] |
| TX boundaries | إنشاء `IN_PROGRESS` وحفظ passengers ثم COMMIT؛ بعد نتيجة reserve الناجحة تُحفظ snapshot و`PENDING` و`expiresAt` في معاملة أخرى |
| External call | Flight reserve خارج Booking DB TX؛ Flight تنفذ معاملة inventory محلية تخصها |
| DB result | Booking + passengers + snapshot السعر والرحلة؛ `totalAmount = price × passengerCount` |
| Kafka event | لا يوجد BookingCreated في Sprint 6؛ لا نخترع حدثًا من هذا السياق |
| Failure | رفض reserve القطعي يحذف claim؛ timeout/5xx قد يعني أن reserve حصل فعلًا، فيبقى أثر durable ويُطلب reconciliation بدل blind reserve retry |
| Test evidence | [BookingServiceImplTest][b-service-test] و[FeignFlightClientTest][b-flight-test]؛ ليست دعوى تشغيل Flight حقيقية ضمن Kafka tests |

إذا reserve نجحت ثم `finalizeBooking` رمت استثناء، يفحص `handleFinalizeFailure()` الحالة المحفوظة قبل التعويض: إذا وجد `PENDING` يرجع النجاح، وإذا أثبت أن الصف ما زال `IN_PROGRESS` يحاول compensation release. إذا لم يستطع التحقق من نتيجة COMMIT، لا يحرّر المقاعد تخمينًا. فشل تعويض معروف/غامض قد يترك `FAILED` للمراجعة. **استثناء اتصال DB لا يثبت أن COMMIT لم يحصل.**

### Scenario B2 — Start the protected payment window

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | Payment تستدعي `POST /internal/bookings/{bookingId}/start-payment` مع user reference |
| Preconditions | المالك مطابق؛ `PENDING` و`expiresAt > now`، أو replay لنافذة `PAYMENT_PENDING` صالحة |
| Classes / methods | `InternalBookingPaymentController.startPayment` → `BookingServiceImpl.startPayment` → `startPaymentWindow` |
| TX / external | CAS محلية `REQUIRES_NEW` ثم COMMIT؛ استدعاء REST نفسه خارج Payment DB TX |
| DB result | أول انتقال فقط `PENDING → PAYMENT_PENDING` يستبدل deadline بـ`now + paymentWindowMinutes`؛ replay لا يمدد النافذة |
| Kafka event | لا يوجد حدث لفتح النافذة |
| Failure | خسارة CAS تعيد قراءة الحالة؛ تعاد snapshot إذا فاز طلب متزامن بنافذة صالحة، وإلا رفض eligibility |
| Test evidence | `BookingServiceImplTest` و[BookingTransactionServiceImplTest][b-tx-test] |

القيم الفعلية في `application.properties`: Booking TTL تساوي **30 دقيقة** وpayment window تساوي **45 دقيقة**. لا تعتمد على default داخل annotation قد يختلف عن configuration المختار.

### Scenario B3 — Confirm Booking after verified payment

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | `POST /internal/bookings/{bookingId}/payments/{paymentId}/confirm` من Payment مع paymentId |
| Preconditions | `PAYMENT_PENDING` و`expiresAt > now` و`paymentId IS NULL` داخل CAS؛ confirmed بنفس paymentId هو replay ناجح |
| Classes / methods | `BookingServiceImpl.confirmPayment` → `BookingTransactionServiceImpl.confirmPayment` → `BookingRepository.confirmPayment` |
| TX | CAS + fresh `findById` بعد clear + `bookingConfirmed(snapshot)` + `OutboxWriter.append` داخل `REQUIRES_NEW` واحدة |
| External call | REST من Payment فقط؛ لا network call داخل معاملة Booking النهائية |
| DB result | `CONFIRMED`, paymentId, confirmedAt وBookingConfirmed row يلتزمون معًا |
| Kafka event | `BookingConfirmed` إلى `booking.events.v1` لاحقًا، وليس إرسالًا مباشرًا أثناء REST |
| Failure | CAS loss لا يكتب حدثًا؛ append/serialization failure أو ALREADY_EXISTS بعد CAS win يرجع الانتقال؛ confirmed بدفعة أخرى يُرفض |
| Test evidence | [ConfirmPaymentOutboxIT][b-confirm-it] و[ConfirmPaymentOutboxSerializationIT][b-confirm-serialization-it] |

`transitionStatus()` العامة ترفض `CONFIRMED/EXPIRED/CANCELLED`، حتى لا يستطيع caller تخطي المعاملة التي تكتب الحدث. Repository CAS تزيد `version` وتحدّث timestamp وتستخدم `flushAutomatically/clearAutomatically`؛ لا يعتمد القرار على snapshot قديمة فقط.

### Scenario B4 — BookingExpired after Flight release

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | [BookingCleanupJob.cleanup][b-cleanup] كل 60 ثانية بـfixed delay → `expireDueBookings()` |
| Preconditions | query تعيد `PENDING/PAYMENT_PENDING` و`expires_at <= now`؛ batch=200 وبحد أقصى 20 batches لكل sweep |
| Classes / methods | [BookingExpirationServiceImpl.expireOne][b-expiry] → factory `prepareBookingExpired` → generic CAS إلى EXPIRING → `Flight.releaseSeats` → `completeExpiry` |
| TX boundaries | prepare/serialize قبل claim؛ claim COMMIT؛ شبكة؛ final CAS + fresh snapshot + Outbox INSERT + COMMIT |
| DB result | CAS الفائزة وحدها تصل `EXPIRING → EXPIRED` مع حدث واحد |
| Kafka event | `BookingExpired`؛ payload فيه effective `expiresAt`، وoccurredAt من final `updatedAt` |
| Failure | claim loss: لا release؛ release غير محسومة: يبقى EXPIRING؛ final CAS loss: لا حدث؛ final append failure: rollback إلى EXPIRING ولا يمكن إلغاء تحرير Flight |
| Test evidence | [BookingExpirationServiceImplTest][b-expiry-test] و[CompleteExpiryOutboxIT][b-expiry-it] |

الـprepared payload يُقارن بالـsnapshot النهائية في factory: bookingId/userId/expiresAt يجب أن تتطابق. سباق أول `startPaymentWindow` محمي لأن تمديد deadline يغيّر الحالة من PENDING إلى PAYMENT_PENDING؛ claim مبنية على PENDING القديمة تخسر. Replay على PAYMENT_PENDING لا يمدد deadline. لا يوجد JSON cache أو Redis.

### Scenario B5 — User cancellation without releasing twice

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | `POST /api/bookings/{bookingId}/cancel` |
| Preconditions | CUSTOMER owner عبر `findByIdAndUserId` أولًا؛ الإلغاء يبدأ من PENDING فقط، ولا يُسمح من PAYMENT_PENDING |
| Classes / methods | `BookingServiceImpl.cancelBooking` → `prepareBookingCancelled` → CAS `PENDING → CANCELLING` → Flight release → `completeCancellation` |
| TX / external | نفس ترتيب prepare → claim COMMIT → network → final TX؛ لا Booking DB TX حول Flight |
| DB result | `CANCELLED + BookingCancelled` بنفس final transaction |
| Kafka event | `BookingCancelled`، دون reason أو cancellation timestamp جديد داخل payload |
| Failure | claim loss يمنع release؛ replay لـCANCELLED يرجع snapshot بلا release؛ CANCELLING ترفض كعملية جارية؛ release غير محسومة تترك CANCELLING للمراجعة |
| Test evidence | `BookingServiceImplTest` و[CompleteCancellationOutboxIT][b-cancel-it]: ownership، replay، تزامن الإلغاء وسباقه مع expiry، وحالة DB بعد rollback |

لا توجد deadline eligibility إضافية للإلغاء في هذا المسار: الحالة PENDING وملكية المستخدم هما الشرطان الحاليان. لا توسّع هذا إلى refund مستخدم أو إلغاء CONFIRMED؛ ذلك غير منفّذ.

<a id="s04"></a>
## 4. Payment Lifecycle | محاولة الدفع ليست الدفعة المنطقية

المصدر: [PaymentServiceImpl][p-service] و[PaymentTransactionServiceImpl][p-tx]. علاقة `bookingId` الفريدة تعطي Payment واحدة للحجز، لكن قد توجد PaymentAttempts تاريخية متعددة. `Payment` تحمل amount/currency/userId كـimmutable snapshot من Booking؛ العميل لا يختار الحقيقة المالية.

### ثلاث هويات لا يجوز خلطها

| Identity | الغرض |
|---|---|
| Client `Idempotency-Key` | منع إعادة command مختلف بنفس المفتاح؛ Payment تحفظ hash للمفتاح وrequest fingerprint |
| `PaymentAttempt.providerIdempotencyKey` | ربط عملية provider بالمحاولة، قبل network call |
| Stripe `event.id` | deduplication لتسليم webhook في `stripe_webhook_events`؛ ليس Kafka eventId |

Payment Kafka eventId يُنشأ عند بناء Outbox row ويستقر بعد COMMIT. webhook جديد لنفس canonical attempt لا يعني PaymentSucceeded جديدة.

```mermaid
stateDiagram-v2
    state "Payment financial status" as Payment {
        [*] --> PENDING
        PENDING --> SUCCEEDED: first verified canonical success
    }
    state "BookingConfirmationStatus" as Confirmation {
        state "PENDING" as PendingConfirmation
        [*] --> NOT_STARTED
        NOT_STARTED --> PendingConfirmation: first financial success
        PendingConfirmation --> CONFIRMED: Booking REST accepted
        PendingConfirmation --> REJECTED: definitive Booking rejection
        PendingConfirmation --> PendingConfirmation: ambiguous outcome / retain error
    }
```

`PendingConfirmation` alias تقنية لعقدة `BookingConfirmationStatus.PENDING` في الرسم وليست حالة domain جديدة. لا يوجد `PaymentStatus.REFUNDED` أو PaymentStatus.FAILED في enum الحالية. Refund مستقل عن حقيقة أن المال التُقط.

```mermaid
stateDiagram-v2
    [*] --> INITIALIZING: claimed attempt + COMMIT
    INITIALIZING --> OPEN: Checkout object known and locally finalized
    INITIALIZING --> UNKNOWN: uncertain provider outcome
    INITIALIZING --> FAILED: definitive creation failure
    INITIALIZING --> SUCCEEDED: verified webhook can arrive before OPEN
    OPEN --> SUCCEEDED: verified paid Checkout
    UNKNOWN --> SUCCEEDED: later verified financial truth
    FAILED --> SUCCEEDED: verified success overrides local non-success
    EXPIRED --> SUCCEEDED: verified success remains financial authority
    INITIALIZING --> EXPIRED: provider-confirmed expiry
    OPEN --> EXPIRED: provider-confirmed expiry
    UNKNOWN --> EXPIRED: provider-confirmed expiry
```

الرسم يوضح المسارات المستخدمة؛ method success لا تخفّض Attempt ناجحة. `markAttemptExpiredFromWebhook` لا تخفّض SUCCEEDED إلى EXPIRED. timeout محلي ليس دليل انتهاء Checkout، ولا يكفي لإنشاء attempt ثانية بينما نتيجة الأولى غير محسومة.

### Scenario P1 — Initiate Payment / create Checkout

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | `PaymentController.initiatePayment`: `POST /api/payments` + CUSTOMER + Idempotency-Key |
| Preconditions | input صالح؛ provider adapter موجود؛ idempotency fingerprint مطابق؛ سياق Booking authoritative ومملوك للمستخدم |
| Classes / methods | `claimIdempotency` → `BookingClient.startPayment` → `getOrCreatePayment` → `claimAttemptForInitiation` → `PaymentGateway.createCheckout` → `markAttemptOpen` |
| TX | كل claim/get-create/finalize تستخدم short `REQUIRES_NEW`؛ Payment row lock أثناء قرار attempt؛ COMMIT قبل Stripe |
| External calls | Booking start-payment أولًا بعد idempotency check؛ ثم Stripe Checkout خارج DB TX |
| DB result | Payment PENDING واحدة؛ attempt INITIALIZING ثم OPEN مع references وredirect/expiry؛ idempotency mapping لا يُعاد ربطها بمحاولة أخرى |
| Kafka event | لا حدث على إنشاء Checkout؛ وجود Session ليس capture ماليًا |
| Failure | ambiguous → UNKNOWN؛ existing active INITIALIZING/OPEN/UNKNOWN لا تخلق محاولة provider إضافية؛ succeeded Payment تمنع new attempt من مفتاح جديد؛ provider success ثم فشل OPEN persistence لا يُسمى provider failure |
| Test evidence | [PaymentTransactionServiceImplClaimAttemptTest][p-attempt-test]، [StripePaymentGatewayTest][p-gateway-test] و[StripeAmountConverterTest][p-amount-test] |

المصدر يقيّد Checkout window بـ40 دقيقة مع هامش دقيقة في فحص أهلية بدء محاولة جديدة بالنسبة لنافذة Booking. إعداد provider يتأكد أيضًا من حدود Checkout وdeadline. هذه ليست آلية تمديد تلقائي لكل retry. allow-list الحالية لـStripe conversion: USD/EUR/GBP/AED بمنزلتين، وJPY دون كسور؛ دقة SQL `NUMERIC(19,3)` لا تعني أن كل عملة من ثلاث منازل مدعومة في provider.

### Scenario P2 — Verified financial success and canonical attempt

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | Stripe `checkout.session.completed` مع payment mode و`payment_status=paid` |
| Preconditions | [StripeWebhookVerifier][p-verifier] يتحقق من raw body/signature؛ [StripeCheckoutCompletedHandlerImpl][p-completed] يقرأ metadata/Session؛ المعاملة تتحقق من booking/attempt/provider refs والمبلغ والعملة |
| Classes / methods | `StripeWebhookServiceImpl.processWebhook` → inbox register/claim → handler → `markPaymentSucceededFromWebhook` |
| TX | inbox registration ثم processing claim يلتزمان منفصلين؛ financial TX تقفل Payment، تحفظ attempt SUCCEEDED، تختار canonical، وتكتب Outbox؛ COMMIT قبل Booking REST |
| DB result | أول `Payment PENDING → SUCCEEDED` يثبت succeededAttemptId/succeededAt ويضع booking_confirmation_status=PENDING |
| Kafka event | PaymentSucceeded واحدة من الفرع الأول داخل المعاملة، لا من `canonicalSuccess=true` خارجها |
| Failure | serialization/append/dedup conflict يرجع التغييرات المالية المحلية؛ inbox تصبح FAILED إن أمكن، ويمكن reprocess للـverified webhook؛ Stripe capture الخارجية لم تُلغَ |
| Test evidence | [PaymentOutboxIT][p-atomic-it]: first success، same/different attempt concurrency، replay identity، rollback، signed-webhook retry |

نقطة دقيقة للمقابلات: **`PaymentSuccessResult.canonicalSuccess=true` تُعاد أيضًا لنفس canonical attempt عند replay** كي يستطيع المسار استكمال REST synchronization. لذلك ليست إشارة أن انتقالًا ماليًا جديدًا حصل. Repository فيها `claimFirstSuccessfulAttempt`، لكن المسار الفعلي الحالي يستخدم `findByIdForUpdate` + JPA وليس هذه query غير المستعملة هنا.

إذا نجحت attempt ثانية فعلًا لدى Stripe، تُحفظ هي أيضًا SUCCEEDED، لكن لا يُستبدل succeededAttemptId ولا يخرج PaymentSucceeded ثانٍ. هذا incident مالي يحتاج مراجعة، وليس سببًا لاختراع FAILED أو refund تلقائي جديد.

### Scenario P3 — Duplicate / concurrent webhook delivery

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | إعادة تسليم نفس Stripe eventId، أو webhook آخر يشير لنفس canonical attempt |
| Preconditions | signature ما زالت مطلوبة؛ نفس eventId مع type/body hash مختلف يُرفض بدل إعادة تفسير هويته |
| Classes / methods | [WebhookTransactionServiceImpl][p-inbox-tx]، [StripeWebhookEventRepository][p-inbox-repo]، [StripeWebhookServiceImpl][p-webhooks]، [StripeWebhookController][p-webhook-controller] |
| TX | unique stripe_event_id ثم CAS `RECEIVED/FAILED → PROCESSING`؛ business TXs لا تبدأ عند خسارة ownership |
| External / DB result | IN_PROGRESS duplicate لا تنفذ Booking/Stripe ولا `markFailed/markProcessed` للمالك؛ ALREADY_PROCESSED لا تكرر الأثر |
| Kafka event | same logical transition لا تكتب حدثًا آخر؛ eventId المحفوظ يبقى نفسه |
| Failure / HTTP | owner غير منتهٍ: 503 برسالة ثابتة؛ مكتمل: 200؛ recent refund PENDING: 409؛ unresolved provider/DB processing failure غالبًا 500؛ signature invalid: 400 |
| Test evidence | [StripeWebhookConcurrencyIT][p-http-it] يستخدم HTTP فعليًا وlatches وsnapshot كاملة من inbox؛ [StripeWebhookServiceImplTest][p-webhook-test] يثبت عدم تغيير owner |

```mermaid
stateDiagram-v2
    [*] --> RECEIVED: unique event registration
    RECEIVED --> PROCESSING: claim CAS + COMMIT
    FAILED --> PROCESSING: safe retry claim
    PROCESSING --> PROCESSED: handler completed
    PROCESSING --> FAILED: owned handler failure, if DB writable
    note right of PROCESSING
        Concurrent duplicate: HTTP 503, no state change
        Crash recovery is manual, not an Outbox lease
    end note
    note right of PROCESSED
        Completed duplicate: HTTP 200, no business effects
    end note
```

الاستثناء `StripeWebhookInProgressException` يُرمى **قبل** try/catch المعالجة التي تضع FAILED، ويُترجم محليًا في Controller إلى 503. هذا يمنع duplicate من سحب ownership أو إنهاء retries بينما الطلب الأصلي قد يفشل لاحقًا. التعليق العام عن «كل exception ينتج 5xx» ليس دقيقًا لكل subclass؛ 409 هنا يأتي من `ConflictException` عبر الـglobal advice.

<a id="s05"></a>
## 5. Refund Lifecycle | Payment Succeeded but Booking Expired

هذه **technical compensation** لالتقاط المال ثم رفض Booking للتأكيد بشكل نهائي. ليست user cancellation refund، ولا partial refund، ولا معالجة تلقائية لثاني capture، ولا refund engine عامة.

```mermaid
sequenceDiagram
    participant W as Verified Checkout webhook
    participant P as Payment Service / DB
    participant B as Booking Service
    participant S as Stripe
    W->>P: paid Session verified
    P->>P: TX Payment SUCCEEDED + PaymentSucceeded INSERT + COMMIT
    P->>B: SYNC confirmBooking outside DB TX
    B-->>P: Definitive rejection (e.g. expired)
    P->>P: TX markBookingRejected + COMMIT
    P->>P: TX claimRejectedBookingRefund -> PENDING + COMMIT
    P->>S: First claim only: POST full Refund with stable key + metadata
    S-->>P: Refund ID + observed status
    P->>P: TX recordRefundReference + COMMIT
    alt status succeeded
        P->>P: TX refund SUCCEEDED + PaymentRefunded INSERT + COMMIT
    else pending / requires_action / unresolved
        P->>P: TX refund UNKNOWN, retain ID + COMMIT
        P-->>W: non-2xx; owned inbox FAILED if writable
        Note over P,S: Later retry GETs the same Refund; no new POST
    else failed / canceled
        P->>P: TX refund FAILED, retain ID + COMMIT
        Note over P: No PaymentRefunded; manual financial review
    end
```

Publisher قد ينشر PaymentSucceeded في أي وقت بعد أول COMMIT؛ لا ينتظر refund أو نجاح Booking. الرسم يشرح الترتيب المالي، وليس حاجز نشر واحدًا يجمع الحدثين.

```mermaid
stateDiagram-v2
    [*] --> NOT_STARTED
    NOT_STARTED --> PENDING: first claim authorizes creation
    UNKNOWN --> PENDING: retry authorizes read only
    PENDING --> PENDING: stale claim, read only
    PENDING --> UNKNOWN: pending / requires_action / ambiguous
    PENDING --> SUCCEEDED: verified Stripe succeeded + Outbox
    PENDING --> FAILED: definitive rejection or verified failed/canceled
```

### Scenario R1 — Definitive rejection and a verified successful refund

`RefundStatus.PENDING` هي claim محلية جارية، وليست نسخة مباشرة من Stripe `pending`. الخريطة الفعلية بعد provider response:

| Stripe observation | Gateway Outcome | Local RefundStatus after recording |
|---|---|---|
| succeeded | SUCCEEDED | SUCCEEDED + PaymentRefunded |
| pending / requires_action / missing or unknown status | UNRESOLVED | UNKNOWN مع الاحتفاظ بالمرجع |
| failed / canceled | FAILED | FAILED، دون success event |

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | [BookingConfirmationOrchestratorImpl.confirmBooking][p-confirm-orchestrator] تتلقى `BookingConfirmationRejectedException` |
| Preconditions | Payment ماليًا SUCCEEDED، booking_confirmation_status=REJECTED، canonical attempt موجودة؛ FAILED/SUCCEEDED refunds لا تبدأ create جديدة |
| Classes / methods | [BookingRejectedRefundService.refund][p-refund-service] → `claimRejectedBookingRefund` → gateway → `recordRefundReference` → `markRefundSucceeded` |
| TX boundaries | claim REQUIRES_NEW + COMMIT؛ network؛ reference REQUIRES_NEW + COMMIT؛ final financial TX + append + COMMIT |
| External call | [StripePaymentGateway.refundFullPayment][p-stripe] عبر [StripeRefundClient][p-refund-client]؛ full refund بإغفال amount مع idempotency key ثابت |
| DB result | Payment.status تبقى SUCCEEDED؛ refund_status تصبح SUCCEEDED مع provider_refund_id/refunded_at |
| Kafka event | PaymentRefunded من `markRefundSucceeded()` فقط، بعد رصد Stripe `succeeded`؛ occurrence time هو refundedAt المحلي المحفوظ، لا created timestamp لكائن Stripe |
| Failure | DB finalization failure لا تُصنّف كرفض Stripe؛ reference المحفوظة تبقى، والنهائي يرجع إلى PENDING؛ retry المبكرة 409 ثم stale claim تقرأ نفس refund |
| Test evidence | `PaymentOutboxIT.refundOutboxFailureCannotBeAcknowledgedByEarlyWebhookReplay` و[BookingRejectedRefundServiceTest][p-refund-test] |

`GatewayAmbiguousException` مخصصة لنتيجة غير محسومة؛ لا يجوز أن يؤدي catch واسع إلى تحويل خطأ PostgreSQL بعد نجاح Stripe إلى `FAILED`. الكود يخرج من try/catch الخاص بالشبكة قبل حفظ المرجع والنتيجة. و[PaymentOutboxEventFactory][p-factory] تتحقق من snapshot مالية SUCCEEDED وcanonical attempt قبل بناء العقد.

### Scenario R2 — Pending / requires_action / lost refund response

| Aspect | التنفيذ الحالي |
|---|---|
| Trigger | POST يرجع نتيجة غير نهائية، أو رد الإنشاء يضيع، أو final DB transaction تفشل |
| Preconditions | UNKNOWN أو stale PENDING تعطي claim للقراءة فقط؛ recent PENDING لا تُعترف كاكتمال بل تعطي retryable conflict |
| Classes / methods | `StripePaymentGateway.findRefund(providerPaymentId, providerRefundId, idempotencyKey)` ثم `refundResult`؛ `recordRefundReference/markRefundUnknown` |
| External call | known ID: GET لذلك ID مع التحقق من PaymentIntent؛ lost ID: list بحد أقصى نتيجتين لهذا PaymentIntent، مع فحص hasMore وmetadata |
| DB result | reference قابلة للاستخدام تُحفظ؛ UNKNOWN لا تعني FAILED ولا نجاح Refund |
| Kafka event | لا PaymentRefunded حتى succeeded؛ بعد GET ناجحة نهائية تكتب final transaction حدثًا واحدًا |
| Failure | صفر نتائج/عدة نتائج/قائمة ناقصة/metadata مختلفة تبقي النتيجة unresolved؛ لا POST جديدًا. GET فاشلة لا تثبت أن Refund فشلت |
| Test evidence | [StripeRefundGatewayTest][p-refund-gateway-test]؛ `PaymentOutboxIT.unresolvedStripeRefundLaterSucceedsThroughReadWithoutAnotherCreation`؛ `OutboxPublisherKafkaIT.verifiedWebhookPendingRefundAndReplayPublishBothFinancialFactsWithoutAnotherRefund` |

**الربط الموثوق:** عند الإنشاء نضيف `technical_refund_key=booking-rejected-refund:{paymentId}`. عند فقدان ID، يشترط الكود أن تحتوي القائمة على **Refund واحدة فقط إجمالًا** دون hasMore، وأن تطابق هذا المفتاح والـPaymentIntent. لا يبحث عن أقرب amount، ولا يختار كائنًا عشوائيًا، ولا ينتقي مطابقة من قائمة متعددة. هذا محافظ وقد يترك عملًا يدويًا أكثر، لكنه لا يخاطر بردّ مال إضافي.

`pending/requires_action`، status مفقودة، أو status مستقبلية غير معروفة تُصنف UNRESOLVED. `failed/canceled` نتيجة نهائية فاشلة في هذا المسار. وجود `re_...` وحده ليس إثبات نجاح. كما أن إعادة POST بنفس provider idempotency key ليست وسيلة موثوقة لقراءة status أحدث؛ المسار الحالي يستخدم GET.

إذا سقطت العملية بعد claim وقبل إرسال POST، فقد لا نجد Refund أصلًا. الكود لا يعيد الإنشاء تخمينًا. وإذا انتهت نافذة webhook retries أو علقت inbox في PROCESSING بعد crash، لا يوجد scheduler يتولى الإصلاح؛ يلزم تدخل يدوي آمن. راجع القسمين 11 و14 بدل افتراض recovery غير موجودة.
<a id="s06"></a>
## 6. Transactional Outbox | أين يحصل الالتزام الذرّي؟

كل خدمة تستخدم [OutboxWriter][b-writer] أو [نسخته في Payment][p-writer]، بتنفيذ JDBC هو [JdbcTemplateOutboxWriter][p-jdbc-writer]. `append()` تستخدم `Propagation.MANDATORY`: ترفض العمل بلا transaction موجودة، ولا تفتح COMMIT مستقلة تجعل الحدث منفصلًا عن القرار المالي.

### مواقع الأحداث الخمسة بالضبط

| Event | Semantic transaction method | تحديث الحالة وقراءة snapshot | Factory method |
|---|---|---|---|
| BookingConfirmed | `BookingTransactionServiceImpl.confirmPayment` | confirmation CAS ثم `findById` بعد clearing | `BookingOutboxEventFactory.bookingConfirmed` |
| BookingExpired | `BookingTransactionServiceImpl.completeExpiry` | CAS EXPIRING→EXPIRED ثم fresh snapshot | `bookingExpired(snapshot, prepared)` |
| BookingCancelled | `BookingTransactionServiceImpl.completeCancellation` | CAS CANCELLING→CANCELLED ثم fresh snapshot | `bookingCancelled(snapshot, prepared)` |
| PaymentSucceeded | `PaymentTransactionServiceImpl.markPaymentSucceededFromWebhook`، **first canonical branch only** | Payment row lock؛ JPA saveAndFlush ثم EntityManager.refresh | `PaymentOutboxEventFactory.paymentSucceeded` |
| PaymentRefunded | `PaymentTransactionServiceImpl.markRefundSucceeded` | same-ID successful replay no-op؛ وإلا PENDING→SUCCEEDED، flush/refresh | `paymentRefunded` |

كل صف هنا يكتب حالة المجال وOutbox قبل خروج `REQUIRES_NEW` نفسها. لا يوجد Kafka call في هذه methods. Spring تتيح مشاركة JDBC وJPA لنفس datasource/transaction؛ اختبارات PostgreSQL التي تقرأ **committed state بعد الفشل** تثبت هذا الربط، لا مجرد `verify(writer.append)` على mock.

Writer تحفظ request metadata وserialized JSON عبر `CAST(? AS jsonb)`، وتنتهي SQL فعليًا بـ:

```sql
ON CONFLICT (deduplication_key) DO NOTHING
RETURNING event_id
```

هذه نهاية SQL في المصدر وليست command مستقلة للتشغيل. إذا أعادت ID فالحالة INSERTED؛ إذا لم تُدرج بسبب dedup key فالحالة ALREADY_EXISTS. القيود تفرض كذلك uniqueness لـeventId وJSON object payload. عدم رمي استثناء SQL على dedup يمكّن semantic method من اتخاذ القرار بوضوح دون كسر transaction مسبقًا.

**بعد winning state transition، ALREADY_EXISTS ليست نجاحًا صامتًا:** methods الحالية ترمي unchecked exception لتعود الحالة والحدث معًا. أما replay الطبيعي فيُكتشف قبل ذلك من الحالة/هوية الدفع ولا يصل إلى append جديد. unique key حارس أخير؛ لا يحل محل domain locking أو CAS.

### COMMIT وحدود rollback

```text
LOCAL TX: update domain state + INSERT event
    commit succeeds  -> both durable
    commit rolls back -> neither new state nor new event

REMOTE EFFECT: Flight release / Stripe refund already happened
    later local rollback does not undo that remote effect
```

لهذا تسبق serialization بعض الأفعال الخارجية في expiry/cancel، ولهذا يحتفظ refund flow بمرجع Stripe قبل final transaction. لا يوجد rollback يستطيع إلغاء network side effect تمت بالفعل. ولا يوجد `REQUIRES_NEW` في writer يفصلها عن حالة المجال.

### Timestamp and immutable data policy

- Factories تستخدم Spring-managed Jackson mapper ولا تتصل بالشبكة ولا تستعلم عن بيانات جديدة من خدمة أخرى.
- Booking prepared payloads immutable وتُطابق بالـfinal snapshot قبل append؛ لا إعادة serialization ببيانات متغيرة بعد release.
- Payment تبني payload من snapshot محفوظة ومحدثة داخل المعاملة المالية.
- PostgreSQL timestamp precision هي microseconds؛ fresh snapshot أو refresh تمنع مقارنة قيمة Java nanoseconds بقيمة DB rounded دون إدراك الفرق.
- `Booking.confirmedAt = payload.confirmedAt = occurred_at`، وبالمثل `Payment.succeededAt/refundedAt` مع الحقل الموافق، عند تفسير القيمة المخزنة UTC.
- expiry/cancel تستعمل `updatedAt` النهائية لـoccurredAt. لا تضف clock جديدة في publisher أو writer لتعويضها.

<a id="s07"></a>
## 7. Kafka Publisher | كيف تخرج الحقيقة من PostgreSQL؟

في كل خدمة نفس الأدوار، مع packages مستقلة:

| Role | Booking | Payment |
|---|---|---|
| SQL ownership / results | [JdbcOutboxPublisherStore][b-store] | [JdbcOutboxPublisherStore][p-store] |
| Durable claim snapshot | [ClaimedOutboxEvent][b-claim] | [ClaimedOutboxEvent][p-claim] |
| Envelope + send + ACK handling | [OutboxPublisher][b-publisher] | [OutboxPublisher][p-publisher] |
| Bounds and producer validation | [OutboxPublisherProperties][b-pub-properties] | [OutboxPublisherProperties][p-pub-properties] |
| Opt-in scheduling | [OutboxPublisherJob][b-job] | [OutboxPublisherJob][p-job] |

وجود SQL متكافئة محليًا مقصود للحفاظ على استقلال الخدمة ونفس البروتوكول المثبت، وليس generic messaging framework مشتركة تربط نشر الخدمة بإصدار خدمة أخرى.

### 7.1 Publisher sequence and short transactions

```mermaid
sequenceDiagram
    participant J as OutboxPublisherJob
    participant W as OutboxPublisher
    participant D as PostgreSQL Store
    participant K as Kafka broker
    J->>W: publishBatch (no ambient DB TX)
    W->>D: recoverExpired(batchSize), REQUIRES_NEW
    D-->>W: COMMIT recovered rows / revoked old tokens
    W->>D: claim(batchSize, lease, instanceId), REQUIRES_NEW
    D->>D: SKIP LOCKED heads; PROCESSING + fresh tokens
    D-->>W: COMMIT; immutable claim snapshots
    loop Each claimed head while lease budget remains
        W->>W: Envelope from persisted row
        W->>K: send(stored topic, stored key, JSON)
        Note over W,K: No DB transaction during send or bounded ACK wait
        alt Confirmed ACK
            K-->>W: RecordMetadata with offset
            W->>D: fenced markPublished(sequence, lockToken)
            alt DB commit recorded
                D-->>W: PUBLISHED / lease cleared
            else DB error or unknown commit
                Note over W,D: Log safely; no immediate resend; recovery later
            end
        else Send failure or ambiguous timeout
            W->>D: fenced retry + next_attempt_at + COMMIT
            Note over W,D: If retry recording fails, retain lease for recovery
        end
    end
```

Store operations تستخدم `REQUIRES_NEW`, `READ_COMMITTED`, timeout=5s. `recoverExpired` و`claim` وresult update معاملات منفصلة. لا تعني قائمة claims أن DB locks ما زالت ممسوكة خلال loop؛ انتهت معاملة claim قبل رجوعها.

### 7.2 Exact claim SQL

هذه `CLAIM_SQL` الفعلية في Store؛ `?` هي JDBC parameters، وليست SQL للنسخ إلى production console:

```sql
WITH candidates AS MATERIALIZED (
    SELECT e.outbox_sequence
      FROM outbox_events e
     WHERE e.status = 'PENDING'
       AND e.next_attempt_at <= statement_timestamp()
       AND NOT EXISTS (
           SELECT 1 FROM outbox_events older
            WHERE older.aggregate_type = e.aggregate_type
              AND older.aggregate_id = e.aggregate_id
              AND older.outbox_sequence < e.outbox_sequence
              AND older.status <> 'PUBLISHED'
       )
     ORDER BY e.next_attempt_at, e.outbox_sequence
     LIMIT ?
     FOR UPDATE OF e SKIP LOCKED
)
UPDATE outbox_events e
   SET status = 'PROCESSING',
       attempt_count = e.attempt_count + 1,
       locked_by = ?,
       lock_token = gen_random_uuid(),
       locked_until = statement_timestamp() + (? * INTERVAL '1 millisecond')
  FROM candidates c
 WHERE e.outbox_sequence = c.outbox_sequence
RETURNING e.*
```

- LIMIT وحدها لا تمنع نشر حدث لاحق لنفس Payment؛ `NOT EXISTS` هي head-of-line guard.
- الحارس يرى **كل** older unpublished event، حتى لو next_attempt_at في المستقبل. لهذا retry مؤجلة تمنع تجاوز الحدث.
- إذا instance أخرى تمسك head، تعمل SKIP LOCKED؛ أما successor فغير مؤهلة لأن الرأس ما زال unpublished. النتيجة at most one claimed head لكل aggregate.
- `RETURNING` لا يضمن ترتيب القائمة؛ لا يعتمد correctness على ترتيب Java list عبر aggregates مختلفة.
- `outbox_sequence` identity هي ترتيب إدراج تقني، ليست global transaction commit order. صحة ترتيب إدراج أحداث نفس Payment تأتي من row lock والمسار المالي؛ الحارس يكملها بعد الالتزام.

### 7.3 Lease, recovery and fencing

```mermaid
stateDiagram-v2
    [*] --> PENDING: domain transaction commits outbox row
    PENDING --> PROCESSING: due head claimed with new token
    PROCESSING --> PUBLISHED: confirmed ACK + matching token + DB commit
    PROCESSING --> PENDING: failure/timeout retry + next_attempt_at
    PROCESSING --> PENDING: expired lease recovery revokes token
    note right of PROCESSING
        Lease expiry alone does not revoke ownership
        Recovery/reclaim makes stale updates lose
    end note
```

`locked_by` هو diagnostic instance ID؛ **lockToken** هو fence الحقيقي. كل claim تولّد token جديدة لكل صف. Recovery تختار expired PROCESSING rows بحد batch وتعمل SKIP LOCKED، ثم تعيد PENDING وتصفّر lease fields وتكتب `LEASE_EXPIRED`. محاولة جديدة، لا recovery، هي التي تزيد attempt_count.

شرط ACK update الفعلي:

```sql
WHERE outbox_sequence = ? AND status = 'PROCESSING' AND lock_token = ?
```

لا يوجد فيه `locked_until > now` عمدًا. انتهاء الوقت يجعل الصف **قابلًا** للاستعادة، لكنه لا يغير المالك بذاته. إذا وصل ACK بعد deadline وقبل recovery، يستطيع تسجيل النجاح. إذا فازت recovery بالـrow lock أولًا فقد ألغت token، فيخسر ACK القديم. Retry update تستخدم نفس fence. نتيجة صفر صفوف لا تسمح للworker بتجاوز الملكية أو كتابة حالة بديلة.

### 7.4 Confirmed ACK, ambiguity and retry

`OutboxPublisher.publishOne` يبني envelope من request المخزنة، ويرسل `KafkaTemplate<String,String>` ثم ينتظر future بمهلة محددة. النجاح يتطلب RecordMetadata مع offset. لا يكتب PUBLISHED لمجرد أن `send()` رجعت future.

تسجيل PUBLISHED يقع خارج catch الخاص بفشل Kafka. إذا ACK نجحت ثم PostgreSQL فشلت، لا نعتبرها Kafka failure ولا نرسل فورًا ولا نعيد الحالة PENDING تخمينًا. الصف قد يكون PUBLISHED إن حصل COMMIT وضاع رده، أو PROCESSING إن لم يحصل؛ يحدد DB ذلك لاحقًا.

| Failure path | Worker action |
|---|---|
| Jackson/invalid object envelope | fenced retry بـ`ENVELOPE_SERIALIZATION_FAILED` |
| Future timeout | `KAFKA_ACK_TIMEOUT`؛ النتيجة ambiguous ولا تُلغى future كأن ذلك يعيد الإرسال |
| Send exception / failed future | `KAFKA_SEND_FAILED` ثم durable backoff |
| Retry DB update fails | log بالـIDs وerror code/type الآمن؛ يبقى leased row قابلة للاستعادة |
| ACK DB update fails | لا blind resend؛ تترك الاستعادة للـStore |
| Interruption / shutdown | يحافظ على interrupt flag ويتوقف عن بدء sends؛ لا DB call على interrupted path |

Backoff exponential مع jitter تقني بين 0.8 و1.2 تقريبًا، bounded بالـbase والـcap؛ eligibility time تُحسب بـDB clock. لا تتغير business occurredAt. Runtime guard تمنع overlap داخل worker واحدة، و`@PreDestroy stop()` تتزامن مع active-thread ownership قبل interrupt؛ Spring تملك lifecycle للـproducer.

### 7.5 Effective configuration and lease budget

| Property | Default |
|---|---:|
| `*.outbox.publisher.enabled` | false via `OUTBOX_PUBLISHER_ENABLED` fallback |
| `batch-size` / maximum | 5 / 100 |
| `lease` | 300s |
| `ack-timeout` | 35s |
| `lease-margin` | 30s |
| `retry-base` / `retry-max` | 1s / 60s |
| `fixed-delay` / `initial-delay` | 1s / 1s |
| `spring.task.scheduling.pool.size` | 2 |
| Kafka `max.block.ms` | 5000 |
| Kafka `request.timeout.ms` / `delivery.timeout.ms` / `linger.ms` | 10000 / 30000 / 5 |

`*` هنا `booking` أو `payment`، لا property حرفية. Producer غير transactional، `acks=all`, idempotence=true، String serializers، retries≥1 وmax-in-flight≤5. Constructor تتحقق من **effective ProducerFactory config** بما فيها overrides، لا من defaults المعلنة فقط.

```text
ackTimeout > delivery.timeout.ms
delivery.timeout.ms >= request.timeout.ms + linger.ms
5s + batchSize × (maxBlock + ackTimeout + 5s) + leaseMargin < lease
Default required budget = 5 + 5 × (5 + 35 + 5) + 30 = 260s < 300s
```

الـworker تبدأ timer monotonic قبل claim، ثم تفحص بقاء send budget قبل كل send. لذلك زمن claim/serialization يؤثر على الإرسال ولا يُتجاهل. لا يُستعمل هذا timer كساعة للحدث. Fixed delay يمنع تشغيل job نفسها قبل انتهاء السابقة، والworker guard تحمي أيضًا من invocation محلية إضافية. Booking scheduler بحجم 2 تسمح لـBookingCleanupJob بالتقدم أثناء انتظار Kafka؛ هذا لا يضيف distributed scheduler lock.

<a id="s08"></a>
## 8. Event Contracts | ما الذي يستهلكه Sprint 7؟

المصدر: [BookingOutboxEventFactory][b-factory] و[PaymentOutboxEventFactory][p-factory]، records داخل `outbox/event/`، و`OutboxPublisher.envelope`. جميع الأمثلة أدناه توضيحية بمعرّفات اصطناعية وصالحة شكليًا؛ ليست سجلًا ماليًا من قاعدة المستخدم.

### 8.1 Common envelope — exactly eight fields

```json
{
  "eventId": "44444444-4444-4444-8444-444444444444",
  "eventType": "BookingConfirmed",
  "schemaVersion": 1,
  "producer": "booking-service",
  "aggregateType": "BOOKING",
  "aggregateId": "11111111-1111-4111-8111-111111111111",
  "occurredAt": "2026-11-22T08:10:00.123456Z",
  "payload": {
    "bookingId": "11111111-1111-4111-8111-111111111111",
    "userId": "22222222-2222-4222-8222-222222222222",
    "paymentId": "33333333-3333-4333-8333-333333333333",
    "confirmedAt": "2026-11-22T08:10:00.123456Z"
  }
}
```

`payload` كائن JSON؛ ليست string من الشكل `"{\"bookingId\":...}"`. لا تضف deduplication_key أو topic أو lockToken إلى envelope: هذه metadata داخلية في Outbox، ويصل topic/key من Kafka record. `schemaVersion` هو إصدار العقد، لا Flyway version ولا attempt_count.

| Event | Producer | Topic | Aggregate type / ID / Kafka key | Logical deduplication key |
|---|---|---|---|---|
| BookingConfirmed | booking-service | booking.events.v1 | BOOKING / bookingId / bookingId.toString() | `booking-confirmed:{bookingId}` |
| BookingExpired | booking-service | booking.events.v1 | BOOKING / bookingId / bookingId.toString() | `booking-expired:{bookingId}` |
| BookingCancelled | booking-service | booking.events.v1 | BOOKING / bookingId / bookingId.toString() | `booking-cancelled:{bookingId}` |
| PaymentSucceeded | payment-service | payment.events.v1 | PAYMENT / paymentId / paymentId.toString() | `payment-succeeded:{paymentId}` |
| PaymentRefunded | payment-service | payment.events.v1 | PAYMENT / paymentId / paymentId.toString() | `payment-refunded:{paymentId}` |

### 8.2 BookingConfirmed payload

Payload في المثال الكامل أعلاه هي كل الحقول الحالية: `bookingId`, `userId`, `paymentId`, `confirmedAt`. `occurredAt` تساوي confirmedAt المحفوظة. معناها أن Booking قبلت التأكيد؛ PaymentSucceeded وحدها لا تثبت ذلك. لا توجد passenger/contact details أو مبلغ ضمن هذا الحدث.

### 8.3 BookingExpired payload

```json
{
  "bookingId": "11111111-1111-4111-8111-111111111111",
  "userId": "22222222-2222-4222-8222-222222222222",
  "expiresAt": "2026-11-22T08:15:00Z"
}
```

`expiresAt` هي effective deadline التي انتهت، وليست وقت تحرير المقاعد أو وقت إرسال Kafka. يمكن أن تكون envelope.occurredAt مثل `2026-11-22T08:15:02.123456Z` من updatedAt النهائية بعد release. الحدث لا يُدرج لمجرد أن deadline مرّت؛ يلزم اكتمال expiry الفعلي.

### 8.4 BookingCancelled payload

```json
{
  "bookingId": "11111111-1111-4111-8111-111111111111",
  "userId": "22222222-2222-4222-8222-222222222222"
}
```

occurredAt من updatedAt النهائية. لا توجد حقول `reason`, `cancelledAt` أو refund intent في العقد الحالي. المستهلك لا يستنتج refund من هذا الحدث؛ cancellation الحالية تبدأ من PENDING فقط.

### 8.5 PaymentSucceeded payload

```json
{
  "paymentId": "33333333-3333-4333-8333-333333333333",
  "bookingId": "11111111-1111-4111-8111-111111111111",
  "userId": "22222222-2222-4222-8222-222222222222",
  "amount": "240.120",
  "currency": "USD",
  "succeededAt": "2026-11-22T08:09:59Z"
}
```

schemaVersion=1، producer=payment-service، aggregateId/key=paymentId. envelope.occurredAt تساوي succeededAt. الـhandler يستعمل Stripe Event.created إن وُجدت، وإلا fallback UTC؛ لذلك ليست necessarily commit timestamp. `amount` decimal string من `BigDecimal.toPlainString`؛ لا floating-point rounding ولا استنتاج أن كل العملات تقبل ثلاث منازل بسبب شكل المثال.

المعنى للمستهلك: المال التُقط للـcanonical Payment؛ Booking قد تكون مؤكدة، أو مزامنتها pending، أو رفضت وأصبح refund مطلوبًا. لا تُرسل رسالة «الحجز مؤكد» اعتمادًا على PaymentSucceeded وحدها.

### 8.6 PaymentRefunded payload

```json
{
  "paymentId": "33333333-3333-4333-8333-333333333333",
  "bookingId": "11111111-1111-4111-8111-111111111111",
  "userId": "22222222-2222-4222-8222-222222222222",
  "providerRefundId": "re_example_only",
  "refundedAt": "2026-11-22T08:16:00.123456Z"
}
```

occurredAt تساوي refundedAt المحلية المحفوظة بعد verified Stripe success. هذا الحدث يصف **single full technical refund الحالي**؛ لا توجد حقول amount/reason/partial-refund sequence. PaymentSucceeded وPaymentRefunded لهما dedup keys مختلفتان ونفس paymentId key، لذا يستطيع publisher ترتيب حقائق نفس Payment دون تغيير الحدث الأول.

### 8.7 Consumer interpretation checklist

- Producer يعيد نشر نفس durable eventId ومحتواه؛ أنشئ consumer deduplication على eventId، وليس فقط bookingId أو Kafka offset.
- logical deduplication_key غير منشورة؛ لا تتوقع استلامها في payload.
- topicان ومفتاحان مختلفان يعنيان عدم وجود ordering عالمي بين Booking وPayment. حتى داخل aggregate قد تصل delayed duplicate قديمة بعد حدث لاحق.
- userId مرجع ثابت لتحديد المستفيد، وليس email أو تصريحًا لقراءة بيانات شخصية دون سياسة وصول.
- timestamps قيم business snapshot بصيغة UTC، وليست ضمان commit order أو publication order. لا تستخدم occurredAt وحدها لتجاهل إعادة أو لحسم حالة مالية.
- No historical backfill: حدث Refund لاحق لبيانات legacy لا يضمن أن consumer رأى كل الحقائق الأقدم منذ إنشاء النظام.

<a id="s09"></a>
## 9. Database + Flyway | قاعدتان ومسارا اعتماد مختلفان

### 9.1 Booking database

| Migration | المحتوى والسبب |
|---|---|
| [V1__baseline_booking_schema.sql][b-v1] | `bookings`, `booking_passengers`؛ snapshot fields، enum CHECKs، UNIQUE `(user_id,idempotency_key)`، FK للركاب وindexes |
| [V2__create_outbox_events.sql][b-v2] | Outbox مشتركة التصميم مع lease/fencing fields من البداية؛ ليست JPA entity |
| [V3__replace_booking_expiry_index.sql][b-v3] | حذف legacy `(status,expires_at)` index وإنشاء `idx_booking_due ON bookings(expires_at) WHERE status IN ('PENDING','PAYMENT_PENDING')` |

Booking snapshots يمكن أن تكون ناقصة في IN_PROGRESS قبل reserve؛ لا تفترض أن كل الحقول المالية NOT NULL في كل مرحلة. المراجع إلى Flight/Auth هي IDs بين الخدمات، لا cross-database foreign keys. Booking application تستخدم `ddl-auto=validate`؛ إعدادها الحالي ما زال `baseline-on-migrate=true`, `baseline-version=1` لتبني legacy Booking. هذه حقيقة configuration حالية، وليست توصية بنسخها تلقائيًا لخدمة أخرى.

### 9.2 Payment database

| Table | ما تملكه والقيود المهمة |
|---|---|
| `payments` | UNIQUE booking_id؛ amount NUMERIC(19,3)، currency، immutable user/booking refs؛ canonical attempt/time، booking confirmation، refund status/reference/time، optimistic version |
| `payment_attempts` | FK payment_id؛ UNIQUE provider_idempotency_key، و(provider,provider_checkout_id)، و(provider,provider_payment_id)؛ provider/method/status CHECKs |
| `payment_idempotency_records` | UNIQUE `(user_id,idempotency_key_hash)`؛ request_hash وpayment/attempt mappings |
| `stripe_webhook_events` | UNIQUE stripe_event_id؛ event_type/payload_hash وprocessing_status CHECK؛ version وتواريخ الاستلام والمعالجة |
| `outbox_events` | Financial facts + delivery intent؛ لا mapping لها كـJPA entity |

ليس كل UUID reference فيها FK فعلية: succeeded_attempt_id وidempotency mapping references تعتمد أيضًا على checks في التطبيق، فلا تنسب للمخطط قيودًا غير موجودة. منع active attempts المتزامنة يستند إلى **Payment row lock**؛ لا partial unique index للـactive attempts في V1 الحالية.

| Migration | التنفيذ |
|---|---|
| [V1__baseline_payment_schema.sql][p-v1] | schema كاملة للجداول الأربعة على قاعدة فارغة، مطابقة لنموذج Sprint 5 الحالي |
| [V2__align_payment_status_and_create_outbox.sql][p-v2] | تقفل payments، ترفض statuses التاريخية غير المدعومة، تستبدل CHECK القديمة، ثم تنشئ Outbox atomically دون إعادة كتابة الصفوف |

الـreview السابق لـWindows PostgreSQL 17.5 وجد جدول payments ببيانات فعلية وبدون Flyway history/Outbox، وCHECK قديمة تسمح بـREFUNDED رغم أن Java enum الحالية فقط PENDING/SUCCEEDED. `ddl-auto=update` لم تنظف هذا drift. **لم ينفّذ Sprint 6 baseline أو migration على Windows payment_db، وهذه الجولة توثيقية ولم تتصل بها.**

Payment configuration هي `ddl-auto=validate`, `baseline-on-migrate=false`, `clean-disabled=true`. على fresh DB تنفذ V1 ثم V2. على legacy غير فارغة يجب أن يفشل startup إلى أن تُراجع القاعدة ويُسجّل baseline=1 صراحةً ثم تنفذ V2. لا V3 للـPublisher لأن حقول lease/token موجودة في V2. الملف القديم `src/main/resources/static/db_migration_refund_fields.sql` مرجع SQL يدوي، وليس Flyway history ولا دليل تطبيق فعلي.

إجراء backup/rehearsal/preflight/baseline منفصل في [PAYMENT_DATABASE_ADOPTION.md](PAYMENT_DATABASE_ADOPTION.md). لا نكرر commands التي تكتب على القاعدة هنا، ولا نجري clean/repair/reset لإخفاء اختلاف schema. لا event backfill تلقائي للدفعات السابقة.

### 9.3 Outbox schema in each database

| مجموعة | Columns / guarantees |
|---|---|
| Local order | outbox_sequence BIGINT identity primary key؛ ليس business identifier |
| Event identity | event_id UUID unique؛ deduplication_key unique |
| Contract | event_type، schema_version>0، producer، aggregate_type/id، topic، message_key |
| Fact | payload JSONB NOT NULL و`jsonb_typeof(payload)='object'`؛ occurred_at TIMESTAMPTZ |
| Delivery | status PENDING/PROCESSING/PUBLISHED؛ attempt_count≥0؛ next_attempt_at |
| Ownership | locked_by، fresh lock_token، locked_until |
| Result/audit | published_at، bounded last_error، created_at default CURRENT_TIMESTAMP |

state-shape CHECK تفرض: PENDING بلا lease وبلا published_at؛ PROCESSING بجميع lease fields وبلا published_at؛ PUBLISHED بلا lease ومع published_at. لا Outbox FAILED state أو expiry timestamp تحوّل الحالة وحدها.

| Partial index | الخدمة التي يخدمها |
|---|---|
| `idx_outbox_pending_due(next_attempt_at,outbox_sequence) WHERE status='PENDING'` | bounded eligible polling |
| `idx_outbox_processing_lease(locked_until,outbox_sequence) WHERE status='PROCESSING'` | recovery |
| `idx_outbox_unpublished_aggregate(aggregate_type,aggregate_id,outbox_sequence) WHERE status<>'PUBLISHED'` | ordering guard |
| `idx_outbox_published_cleanup(published_at,outbox_sequence) WHERE status='PUBLISHED'` | readiness لفحص/حذف مستقبلي؛ **لا cleanup worker منفذة** |

Domain timestamps تستخدم `TIMESTAMP` مع UTC policy في Java؛ Outbox timestamps تستخدم TIMESTAMPTZ وUTC على wire. Hibernate validate يفحص mapping/schema compatibility لكنه لا يضمن صحة كل CHECK expression أو التاريخ المالي. لذلك migration tests وcatalog inspection تكملانه؛ baseline marker لا تعني schema equality.
<a id="s10"></a>
## 10. Concurrency | أي طلب يفوز ولماذا؟

| Race | Authority / safeguard | نتيجة الخاسر |
|---|---|---|
| طلبا create بنفس user/key | UNIQUE + fingerprint، وليس SELECT مبكر وحده | يقرأ winner؛ body مختلف conflict؛ لا reserve إضافية لمجرد concurrent duplicate |
| أول start-payment مقابل expiry snapshot قديمة | status CAS مع شرط نافذة الدفع؛ deadline تتغير فقط مع PENDING→PAYMENT_PENDING | stale expiry CAS تخسر ولا release |
| confirmation مقابل expiry | confirmation CAS تتطلب PAYMENT_PENDING وfuture deadline؛ expiry CAS تحجز EXPIRING | لا مسار من EXPIRING إلى CONFIRMED في generic service؛ الفائز يحدد المسار |
| طلبا cancellation أو cancellation مقابل expiry | CAS من PENDING إلى intermediate state واحدة | الخاسر لا يحرّر المقاعد؛ terminal replay لا يكرر release |
| طلبا payment initiation | Payment row lock + immutable key mapping + active attempt lookup | لا provider attempt ثانية بينما INITIALIZING/OPEN/UNKNOWN نشطة |
| paid webhooks مختلفة لنفس Payment | Payment row lock في financial transaction | same canonical replay لا event جديدة؛ different real success تحفظ attempt truth دون تغيير canonical |
| نفس Stripe eventId أثناء المعالجة | unique inbox + processing CAS | 503، بلا business call وبلا mutation لحالة المالك |
| refund retry متزامنة | row lock + recent PENDING conflict؛ stale/UNKNOWN read-only claim | لا blind POST؛ نفس provider reference تُراجع ولا تُستبدل بمرجع مختلف |
| publisher instances متعددة | SKIP LOCKED + older-unpublished guard + token per row | تخطي row المقفلة، دون تجاوزها بحدث لاحق لنفس aggregate |
| old ACK مقابل recovery | row lock + matching PROCESSING/token | نتيجة قديمة بعد revoke تؤثر على صفر rows |

### Booking confirmation versus expiry — two distinct facts

إذا deadline صارت في الماضي لكن scheduler لم يصل بعد، تبقى Booking PAYMENT_PENDING مؤقتًا، ومع ذلك confirmation CAS ترفضها بسبب `expiresAt > now`. لا تنتظر الحالة EXPIRED كي ترفض التأكيد. وإذا scheduler حجز EXPIRING أولًا، لا تستطيع confirmation الفوز لاحقًا. أما إذا confirmation التزمت، فلا claim expiry من الحالة السابقة تستطيع تحرير مقاعد الحجز المؤكد.

Stripe success قد تصل متأخرة حتى لو event.created أقدم من زمن معالجة webhook. Booking تتحقق من نافذتها الحالية، لا من وقت Stripe القديم لاستعادة أهلية منتهية. النتيجة يمكن أن تكون capture ماليًا صحيحًا وBooking rejection صحيحة في الوقت نفسه؛ technical refund هي التعويض الحالي بين الحقيقتين.

### Three layers of idempotency

1. **Command identity:** request keys + hashes، لمنع إعادة أمر مختلف أو reserve/Checkout إضافية.
2. **Financial/domain identity:** status CAS / Payment row locks / canonical attempt / stable provider refund reference.
3. **Delivery identity:** inbox Stripe eventId، Outbox logical dedup key، ثم Kafka eventId الذي ستعتمده Notification.

حماية layer واحدة لا تلغي بقية layers: processed webhook لا تضمن عدم إعادة Kafka record بعد ACK-state failure، وidempotent Kafka producer لا تمنع ثاني Stripe refund.

<a id="s11"></a>
## 11. Failure Scenarios | كيف نقرأ incident دون اختراع نجاح؟

[SPRINT6_FAILURE_MATRIX.md](SPRINT6_FAILURE_MATRIX.md) هي الجدول الكامل. هنا walkthroughs تربط مراحل العطل بالحالة المحفوظة والاختبار، دون نسخ المصفوفة كلها.

### F1 — Kafka unavailable, then recovery

| المرحلة | ماذا يحدث فعليًا؟ |
|---|---|
| Trigger / precondition | حدث ملتزم PENDING؛ Kafka تتعطل قبل أو أثناء send |
| Entry / transaction | `OutboxPublisher.publishBatch` تستعيد leases ثم Store.claim تلتزم PROCESSING/token=T1 |
| External call | send خارج DB TX تفشل أو future تصبح timeout؛ لا نفترض عدم وصول record عند ambiguity |
| DB result | fenced retry تعيد PENDING، تضع next_attempt_at وsafe diagnostic code؛ إن فشلت كتابة retry يبقى PROCESSING |
| Ordering | الحدث الأحدث لنفس aggregate يبقى محجوبًا؛ aggregates أخرى تستطيع التقدم |
| Recovery | poll لاحق بعد backoff، أو expired lease recovery؛ claim token جديدة مع **نفس eventId/payload/key/topic/occurredAt** |
| Kafka result | الإرسال الناجح اللاحق يتبعه PUBLISHED؛ وجود duplicate ممكن إذا send القديمة وصلت متأخرة |
| Test evidence | كلا الخدمتين: `OutboxPublisherKafkaIT.brokerOutage_preservesPendingEvent_andRestoredBrokerDeliversSameIdentity`؛ worker unit tests تفصل local timeout عن definite failed future |

الاختبار يوقف broker Testcontainer مؤقتًا بـpause/unpause ولا يلمس Kafka Compose. يغيّر eligibility في قاعدة الاختبار فقط لتسريع recovery؛ التشغيل المحلي الحقيقي يعتمد backoff ولا يحتاج تعديلًا يدويًا لـnext_attempt_at.

### F2 — Kafka ACK succeeded, PostgreSQL result update failed

```text
Outbox PROCESSING / eventId=E / token=T1
    -> Kafka accepts record E at offset O1
    -> markPublished DB update fails, or its commit result is unknown
    -> no immediate resend; no KAFKA_SEND_FAILED rewrite
    -> if DB actually committed: row is PUBLISHED, no recovery needed
    -> otherwise: lease expires; recovery revokes T1; claim gets T2
    -> Kafka accepts record E again at offset O2
    -> markPublished(T2) commits
Consumer sees E twice; financial event identity did not change.
```

| Aspect | الربط التنفيذي |
|---|---|
| Classes / TX | `OutboxPublisher.publishOne` تفصل catch تسجيل ACK عن catch الشبكة؛ `markPublished` معاملة fenced مستقلة |
| DB result | الحالة الحقيقية تُقرأ من DB؛ لا تستنتج عدم حصول COMMIT من exception اتصال |
| Failure boundary | stale worker T1 لا يمكنها كتابة نجاح أو retry بعد recovery/reclaim |
| Remote limit | fence لا تسحب Kafka request وصلت أصلًا إلى الشبكة |
| Test evidence | `OutboxPublisherKafkaIT.realDatabaseFailureAfterKafkaAck_causesSafeRedeliveryWithSameEventId` تستخدم PostgreSQL trigger ترفض PUBLISHED update؛ real consumer تثبت duplicate بنفس ID |

لا توجد distributed transaction لحل window بين broker ACK وDB commit. اختيارنا هو duplicate قابلة للتعرف بدل فقد حدث ملتزم.

### F3 — Stripe succeeded, Booking already expired

هذه سلسلة Section 5، مع نقطة إضافية: `PaymentSucceeded` و`BookingExpired` ليستا حقيقتين متناقضتين. الأولى عن المال، والثانية عن صلاحية inventory hold. Payment لا تعود FAILED لتبدو متوافقة مع Booking. يلزم definitive rejection عبر REST، ثم first refund claim، ثم Stripe result، ثم PaymentRefunded إن كانت succeeded.

إذا رد Booking timeout بدل definitive rejection، لا تُنشأ Refund؛ `recordBookingConfirmationError` تحتفظ بfinancial SUCCEEDED مع synchronization pending. الدليل: [BookingConfirmationOrchestratorImplTest][p-confirm-test] و`PaymentOutboxIT.ambiguousBookingResultDoesNotRefundOrUndoFinancialSuccess`.

### F4 — Refund already succeeded remotely; local final transaction rolls back

تكون reference قد التزمت في `recordRefundReference`، ثم يفشل INSERT أو serialization داخل `markRefundSucceeded`. تبقى Payment SUCCEEDED وrefund PENDING مع reference وبلا refundedAt/PaymentRefunded جديدة. أول retry مبكرة لا تُغلق webhook كـPROCESSED؛ تحصل على conflict وتبقى inbox FAILED إن أمكن. بعد مهلة stale claim تُقرأ نفس Refund، ثم تعاد final transaction الذرية.

هذا لا يعيد المال مرتين، ولا يرجع Stripe effect. `StripeWebhookConcurrencyIT` يثبت أيضًا أن نسخة webhook متزامنة أثناء owner فعالة تعود 503 ولا تغيّر snapshot inbox. بعد نجاح owner/retry تصبح PROCESSED، وreplay اللاحقة 200 بلا أثر جديد.

### F5 — Recovery gaps that are not Outbox lease recovery

- **EXPIRING/CANCELLING بعد release غير محسومة أو final append failure:** sweep الحالية لا تستعيدها تلقائيًا. قبل أي قرار يدوي افحص حقيقة Flight؛ لا تكرر release تخمينًا.
- **INITIALIZING/UNKNOWN attempt:** لا توجد generic provider-reconciliation job. local timeout لا يبيح charge أو attempt جديدة.
- **Webhook PROCESSING بعد crash:** لا lease/token استعادة لهذه inbox؛ returning 503 لا يصلحها وحده. تحقق أن owner انتهت فعلًا قبل أي معالجة تشغيلية.
- **Refund UNKNOWN بلا provider identity موثوقة:** لا create جديدة لمجرد مرور الزمن. قد يلزم financial review حتى لو لم تُنشأ Refund أصلًا قبل crash.
- **انتهاء retries لدى Stripe:** لا توجد job داخل النظام تُكمل تلقائيًا؛ durable local state تسهّل التحقيق ولا تعني وجود عامل ينفذه. لا نعتمد على مدة retry ثابتة لتقديم ضمان domain completion.

وجود logs تشير إلى reconciliation في code comments القديمة لا يعني أن recovery subsystem موجودة. الفصل بين «قابل للاستعادة تشغيليًا» و«سيُستعاد آليًا» جزء من العقد الفعلي.

<a id="s12"></a>
## 12. Testing + Evidence | كيف نثبت الضمانات؟

### 12.1 Evidence provenance

الأرقام التالية طابقت [SPRINT6_VALIDATION.md](SPRINT6_VALIDATION.md) وملفات XML الموجودة من آخر تنفيذ كامل. **لم نشغّل Maven أو Docker أو migrations في جولة التوثيق هذه.** لا ننسب نتائج قديمة إلى تنفيذ جديد.

| Service | Unit passed | Integration passed | Skipped | Failures / errors |
|---|---:|---:|---:|---:|
| Booking | 129 | 98 | 0 | 0 |
| Payment | 131 | 61 | 1 | 0 |
| Combined | 260 | 159 | 1 | 0 |

**419 passed, 1 skipped.** Payment Surefire اكتشفت 132 tests، واحدة منها `PaymentServiceApplicationTests.contextLoads` المعطلة سابقًا؛ ليست 132 passes. Full random-port HTTP وdisabled-publisher integration tests تغطي startup فعليًا ضمن نطاقها.

آخر التنفيذ الكامل كان من temporary source copy لعزل تضارب IntelliJ target outputs، مع 216 input hashes متطابقة عند التحقق. تفاصيل مكان logs وXML وmanifest موجودة في validation document، وقد تنظفها OS لاحقًا؛ المستند يبقى سجلًا للتنفيذ لا artifact دائمًا يعتمد عليه build.

الأمر القابل للإعادة من repository root، مع Docker running:

```powershell
mvn -B -ntp -pl services/booking-service,services/payment-service -am verify
```

إذا احتجت نفس Maven cache المستخدم في آخر تشغيل:

```powershell
mvn -B -ntp '-Dmaven.repo.local=C:\Users\USER\.m2\repository' -pl services/booking-service,services/payment-service -am verify
```

Surefire تشغّل `*Test`؛ Failsafe في POMs تشغّل `*IT` عبر integration-test ثم verify. `mvn test` وحده لا يكفي للادعاء بأن PostgreSQL/Kafka integration tests اشتغلت. افحص summary والـXML، ولا تحوّل Docker startup failure إلى skipped tests ثم تدّعي completion.

### 12.2 Guarantee-to-test map

| Guarantee | Evidence in repository |
|---|---|
| creation claim/idempotency، authoritative snapshot، reserve/finalize failures | `BookingServiceImplTest`, `RequestHashServiceImplTest`, `FeignFlightClientTest` |
| Booking confirmation + one event + timestamp equality + CAS loss/dedup rollback | `ConfirmPaymentOutboxIT`, `ConfirmPaymentOutboxSerializationIT` |
| expiry/cancel preparation before side effects، release order، ownership/replay، races and final rollback | `BookingExpirationServiceImplTest`, `BookingServiceImplTest`, `CompleteExpiryOutboxIT`, `CompleteCancellationOutboxIT` |
| mandatory writer، JSON shape، durable deduplication | `JdbcTemplateOutboxWriterIT` في Booking وwriter cases داخل `PaymentOutboxIT` |
| first canonical Payment success، other real successful attempt، retry and financial rollback | `PaymentOutboxIT`, `PaymentTransactionServiceImplClaimAttemptTest` |
| refund status classification، stable correlation، no blind POST، reference persistence | `StripeRefundGatewayTest`, `BookingRejectedRefundServiceTest`, `PaymentOutboxIT` |
| real HTTP duplicate owner isolation and 503/200/400 mapping | `StripeWebhookConcurrencyIT`؛ owner block بـlatches لا sleeps |
| bounded Store transactions، competing claims، head blocking، SKIP LOCKED، recovery and stale fences | [Booking Store IT][b-store-it] و[Payment Store IT][p-store-it]، 19 cases لكل واحدة |
| real wire contracts / outage / ACK-state DB failure / ordering / multiple workers | [Booking Kafka IT][b-kafka-it] و[Payment Kafka IT][p-kafka-it]، 8 cases لكل واحدة |
| verified webhook → financial rows → unresolved refund → GET success → both Kafka facts | Payment `OutboxPublisherKafkaIT.verifiedWebhookPendingRefundAndReplayPublishBothFinancialFactsWithoutAnotherRefund` |
| disabled startup while Kafka unreachable | [Booking disabled IT][b-disabled-it] و[Payment disabled IT][p-disabled-it] |
| local overlap، interruption، timeout ambiguity، shutdown، DB error classification and lease budgeting | `OutboxPublisherTest`, `OutboxPublisherPropertiesTest` |
| real scheduler opt-in/fixed delay/failure continuation؛ Booking cleanup coexistence | `scheduler/OutboxPublisherJobTest` في كل خدمة |
| reproducible schemas and historical drift safety | [BookingSchemaMigrationIT][b-schema-it] و[PaymentSchemaMigrationIT][p-schema-it] |

أعداد Payment integration التفصيلية: PaymentOutboxIT=27، Store=19، Kafka=8، disabled startup=1، migration=3، HTTP concurrency=3؛ المجموع 61.

### 12.3 What “real integration” means here

PostgreSQL فعلية داخل Testcontainers: الاختبارات تقرأ state ملتزمة بعد خروج المعاملة، وتحقن triggers لفشل writes، وتستخدم threads/connections مستقلة للسباقات. Kafka فعلية مع producer وconsumer test-only؛ assert على topic/key/envelope/offsets وduplicate eventId، لا mock ACK فقط.

Stripe وBooking HTTP clients في financial-to-Kafka test هما external test doubles؛ signature verification وباقي Service/Repository/Writer/Store/Worker حقيقية. هذا **لا يثبت live Stripe charge/refund** أو end-to-end تشغيل كل الخدمات عبر Gateway في نفس الاختبار. بعض Booking legacy tests تستخدم PostgreSQL 16، وpublisher tests PostgreSQL 17؛ Kafka image المثبتة `apache/kafka:4.2.1`. لا تختزل ذلك إلى أن كل الاختبارات استعملت نسخة DB واحدة.
<a id="s13"></a>
## 13. Local Operations | تشغيل آمن ومراقبة مفيدة

تفاصيل الإعداد في [infra/dev/README.md](../../infra/dev/README.md)، [compose.yml](../../infra/dev/compose.yml)، و[Initialize-Topics.ps1](../../infra/dev/Initialize-Topics.ps1). هذا القسم دليل قراءة وتشغيل مستقبلي؛ لم تُنفّذ commands هنا خلال تحرير المرجع.

### 13.1 Choose the database before enabling a publisher

| اختيار | المعنى |
|---|---|
| Windows PostgreSQL `localhost:5432` | بيانات تطوير موجودة؛ Payment لم تُعتمد لها Flyway بعد. لا تشغّل النسخة الجديدة عليها كأنها جاهزة |
| Optional Docker DBs `15432–15435` | قواعد منفصلة وvolumes مستقلة؛ Payment على 15435/`payment_owner` إذا أُنشئت. لا نسخ للبيانات القديمة |
| Testcontainers | قواعد disposable خاصة بالاختبارات؛ لا تستخدم Windows DB ولا Compose volumes |

أنشئ IntelliJ run configuration منفصلة إذا اخترت DB جديدة، مع `SPRING_DATASOURCE_URL/USERNAME/PASSWORD` من الإعداد الخاص. لا تطبع password file ولا تضعها في Git. تفعيل publisher يرسل **كل backlog مؤهلة في القاعدة المختارة**؛ ليس demonstration event مؤقتًا.

### 13.2 Kafka and topic provisioning

```powershell
docker compose -f infra/dev/compose.yml up -d --wait kafka
& ./infra/dev/Initialize-Topics.ps1
```

Helper تنشئ `booking.events.v1` و`payment.events.v1` إذا كانتا مفقودتين، وتتحقق من 3 partitions وRF1. إذا existing topic مختلفة، تفشل للمراجعة ولا تغيّر partition count أو records. Kafka auto-create-topics معطلة في Compose. مع env file استعمل نفس الملف في Compose وفي helper كما يشرح README.

Host applications تستخدم `localhost:19092`؛ container clients تستخدم `kafka:9092`. single-node KRaft/RF1 إعداد تطوير. لا تغيّر topic partitions أثناء ordering-sensitive backlog دون خطة؛ key distribution قد تتغيّر.

لكل IntelliJ service process، بعد جاهزية DB المختارة:

```text
KAFKA_BOOTSTRAP_SERVERS=localhost:19092
OUTBOX_PUBLISHER_ENABLED=true
```

اترك toggle false/unset لتشغيل الخدمة بلا نشر. property prefix مختلف: `booking.outbox.publisher.*` أو `payment.outbox.publisher.*`. الأمثلة الصحيحة للـenvironment overrides تزيل dash داخل العنصر: `PAYMENT_OUTBOX_PUBLISHER_BATCHSIZE`, `PAYMENT_OUTBOX_PUBLISHER_ACKTIMEOUT`, `PAYMENT_OUTBOX_PUBLISHER_FIXEDDELAY`. لا تتجاوز lease/timeout validation لمجرد تقليل زمن الاختبار المحلي.

الـscheduling مفعّلة في application classes، لكن وجود `OutboxPublisherJob` مشروط بـenabled=true. تعطيل publisher لا يعطّل BookingCleanupJob. لا HTTP “publish now” endpoint ولا production logging consumer.

### 13.3 Read-only Outbox inspection

شغّل هذه الاستعلامات فقط بعد التأكد من **قاعدة الخدمة المقصودة** وبوصول قراءة مناسب؛ هي أمثلة تشخيص، لا تعليمات لتعديل الحالة. إذا كانت Payment Outbox غير منشأة بعد على Windows، راجع adoption ولا تنشئ جدولًا يدويًا كي تنجح الاستعلامات.

```sql
BEGIN READ ONLY;

SELECT status, count(*) AS event_count, min(created_at) AS oldest_created_at
FROM outbox_events
GROUP BY status;

SELECT outbox_sequence, event_id, event_type, aggregate_type, aggregate_id,
       status, attempt_count, next_attempt_at, locked_until, published_at,
       last_error
FROM outbox_events
WHERE status <> 'PUBLISHED'
ORDER BY outbox_sequence
LIMIT 50;

SELECT event_id, event_type, aggregate_id, locked_by, locked_until
FROM outbox_events
WHERE status = 'PROCESSING' AND locked_until <= statement_timestamp()
ORDER BY locked_until
LIMIT 50;

COMMIT;
```

للتعرف على حدث أحدث محجوب خلف رأس قديم:

```sql
SELECT e.event_id AS blocked_event, e.aggregate_id,
       older.event_id AS older_unpublished, older.status, older.next_attempt_at
FROM outbox_events e
JOIN outbox_events older
  ON older.aggregate_type = e.aggregate_type
 AND older.aggregate_id = e.aggregate_id
 AND older.outbox_sequence < e.outbox_sequence
 AND older.status <> 'PUBLISHED'
WHERE e.status = 'PENDING'
ORDER BY e.outbox_sequence, older.outbox_sequence
LIMIT 50;
```

هذه SELECT فقط؛ يمكن وضعها أيضًا داخل `BEGIN READ ONLY`. قد تظهر عدة أقدم rows لنفس event، لا تخلط ذلك مع تعدد current owners. لا نحتاج payload أو personal data لتشخيص أغلب scheduling/lease incidents.

### 13.4 Interpret before intervening

| Observation | القراءة الصحيحة |
|---|---|
| PENDING وnext_attempt_at مستقبلية | backoff طبيعية، وليست فقد حدث |
| PENDING قديمة وattempt_count ترتفع | فشل متكرر؛ افحص broker/topic/config وsafe error code والـhead guard |
| PROCESSING ضمن lease | active owner محتملة؛ لا تسحب token يدويًا |
| PROCESSING expired | قابلة للاستعادة في poll مفعّلة؛ إذا استمرت افحص job/DB access/config، لا تفترض وجود domain recovery |
| PUBLISHED | confirmed ACK ثم DB recording؛ لا تثبت أن Notification استهلكتها أو أرسلت رسالة |
| Refund UNKNOWN أو Booking EXPIRING | حالات مجال خارج Outbox retry؛ تحتاج مراجعة الأثر الخارجي قبل أي تعديل |

يمكن فحص وجود topic/partitions بأمر describe في README. إثبات محتوى Kafka يحتاج test-only/local consumer بأدواتك المختارة أو integration tests؛ لم نضف consumer إنتاجية للمراقبة. لا تعالج incident بتغيير eventId أو حذف الرأس أو إعادة POST/Flight.releaseSeats عشوائيًا.

الـnew JARs تستبعد private `application-local.properties/yml/yaml`؛ هذا لا ينظف artifacts قديمة ولا يغني عن حماية credentials. لا تنسخ raw Stripe payloads أو أسرار DB إلى التوثيق/logs أو PR. لا تستخدم volume prune أو `down -v` لإصلاح اعتماد schema؛ توقف عادي مع حفظ volumes موضح في README.

<a id="s14"></a>
## 14. Decisions, Tradeoffs and Known Limitations

| القرار | السبب والحد المقصود |
|---|---|
| PostgreSQL Outbox بدل publish داخل financial TX | قرار مالي وevent intent يلتزمان محليًا؛ Kafka outage لا يُفقد النية |
| No distributed DB transaction / Kafka transaction | لا يمكن لمعاملة واحدة في التطبيق أن تشمل Stripe وFlight وقاعدتي Booking/Payment؛ لا نعطي exactly-once claim غير مثبتة |
| REST commands retained | نحتاج authoritative acceptance/rejection للمقاعد وBooking قبل القرارات التابعة، لا مجرد event delivery |
| No Event Sourcing | الجداول الحالية هي state of record؛ Outbox لا تمثل كل الأوامر/التغييرات ولا يُعاد بناء المجال منها |
| No Saga framework | orchestration + compensation الحالية محدودة وصريحة؛ لم نضف engine أو state persistence مستقلة |
| No generic messaging library | ملكية مستقلة وكود صغير مثبت لكل خدمة؛ extraction عامة ليست شرطًا لصحة المال أو النشر |
| No refund reconciliation worker yet | القراءة الآمنة ضمن retry موجودة، لكن سياسة الاستعادة الشاملة والمراجعة اليدوية ليست Publisher concern |
| No retention worker | PUBLISHED rows تبقى؛ index للcleanup لا تعني implementation مكتملة |
| Poison head remains blocking | لا نتجاوز حقيقة أقدم بصمت؛ diagnosis/manual policy مطلوبة بدل ترتيب مضلل |
| No production consumer | نشر حقيقة لا يعني أن خدمة downstream موجودة أو أكملت side effect |
| Dev Kafka RF1 | سهل للتطوير والاختبار، وليس HA أو ضمان استعادة production storage |
| Explicit Payment DB adoption | الحفاظ على البيانات المالية وCHECK التاريخية يحتاج خطة مختلفة عن fresh schema |

**حدود متبقية يجب ألا تضيع في handoff:**

1. At-least-once تعني duplicates؛ لا يوجد ترتيب عالمي، وlate duplicates لا تضمن physical arrival order.
2. Outbox lease recovery تصلح infrastructure ownership فقط، لا جميع domain intermediate states.
3. إذا webhook retry window انتهت، أو inbox بقيت PROCESSING بعد crash، لا توجد job تعيدها تلقائيًا.
4. Reference مجهولة أو متعددة للـRefund قد تحتاج تدخلًا يدويًا؛ سياسة “لا POST ثانية تخمينًا” مقصودة.
5. لا refund من user cancellation، ولا partial/admin refund، ولا auto-refund لثاني financial success.
6. No historical backfill؛ consumer جديدة لا تملك تلقائيًا تاريخًا كاملًا لكل Payment قديمة.
7. Retention/archival، consumer retry policy، production HA/security deployment وCI/CD ليست منجزات هذه الجولة.
8. Windows payment_db ما زالت خارج adoption؛ نجاح كل integration tests لا يعني أن قاعدة التطوير الموجودة رُحّلت.

### Documentation reconciliation | فروق صُححت في القراءة

- Working designs قد تستعمل phase numbering أو recovery proposals أقدم؛ المرجع الحالي يعتمد numbering المنفّذة ويميز المستقبل.
- كود Payment الحالي row-lock/JPA في first success، لا repository CAS غير المستعملة في هذا المسار.
- قيمة Booking enum `COMPENSATION_FAILED` ليست دليل مسار automatic transition؛ creation compensation الحالية قد تترك FAILED.
- startup configuration تختلف: Booking ما زالت تسمح baseline-on-migrate، وPayment ترفضها. لا ننسخ استراتيجية الأولى للثانية.
- `occurredAt` من business snapshot، وليس exact commit/publication timestamp؛ لا تُستعمل كترتيب شامل.
- أي تعليق قديم يوحي بوجود reconciliation تلقائي أو بأن كل exception ينتج HTTP 5xx يجب قراءته مع المصدر: PROCESSING duplicate=503 وrecent refund PENDING=409، ولا worker domain recovery.
- `PAYMENT_OUTBOX.md` يسجل foundation milestone وأرقامها التاريخية؛ الأرقام النهائية هنا وفي validation تشمل Publisher وP1 regression. لا نجمع تقارير من مراحل مختلفة كأنها تنفيذ واحد.

هذه فروق توثيق/تفسير، وليست تغييرات business أو تنفيذ recovery جديدة في هذه الجولة.

<a id="s15"></a>
## 15. Sprint 7 Handoff | ما الذي تستطيع Notification الاعتماد عليه؟

**كل ما في هذا القسم requirements/decisions للمرحلة القادمة، وليس implementation موجودة.** وصلنا إلى durable facts في Kafka؛ لم نبنِ Notification Service أو consumer inbox أو delivery pipeline لها.

### 15.1 Stable producer promises

- الحقول الثمانية وschemaVersion=1 وعقود payloads في القسم 8 هي نقطة البداية.
- كل durable eventId ثابتة عند إعادة النشر. يمكن التعرف على duplicate حتى عبر Kafka offsets مختلفة.
- BookingConfirmed تصف تأكيد Booking؛ PaymentSucceeded تصف capture ماليًا؛ PaymentRefunded تصف verified full technical refund، لا generic user refund.
- publisher لا يتجاوز older unpublished row لنفس aggregate؛ key تضمن consistent partitioning عندما topic partitioning ثابتة، لكن لا تعد بglobal ordering أو بانعدام late duplicates.
- producer لا ينتظر نجاح Notification ولا ترجع نتيجة إرسال بريد لتغيير حقيقة مالية ملتزمة.

### 15.2 Consumer responsibilities to design and test

| Sprint 7 responsibility | لماذا تحتاجها؟ |
|---|---|
| durable deduplication by eventId | نفس الحدث قد يصل أكثر من مرة أو بعد restart؛ offset وحدها لا تكفي |
| persist processing/notification intent before acknowledging consumption | لا تُعترف بالعمل ثم يضيع بسبب crash؛ استراتيجية offset/DB boundaries يجب اختبارها بوضوح |
| independent external delivery policy | إرسال بريد/رسالة network side effect؛ consumer DB rollback لا يسحب رسالة أُرسلت؛ يلزم تعريف duplicate/retry behavior أو provider idempotency إن توفرت |
| tolerate delayed and out-of-order cross-topic facts | لا تنتظر PaymentSucceeded قبل قبول BookingConfirmed كافتراض بنيوي، ولا تعيد بناء financial truth من ترتيب الوصول فقط |
| validate supported eventType/schemaVersion and JSON object | unknown contracts لا تعني نجاح معالجة؛ قرر policy واضحة بدل silent ignore غير موثّق |
| define contact/preferences source and privacy | userId ليست email؛ تحديد الجهة المخوّلة لبيانات الاتصال قرار مستقل، وليس إضافة أسرار إلى event |
| separate notification failure from financial failure | Kafka/Email outage لا تخفض Payment SUCCEEDED ولا تُلغي Booking CONFIRMED ولا تستدعي refund |
| observable retry/error handling and replay tests | اختبر crash بعد الاستهلاك/قبل persistence وبعد provider send، لا happy path فقط |

قبل التنفيذ احسموا أي events تستدعي أي notifications، وكيف نتعامل مع unknown versions، وتأخر الحقائق، وإعادة التشغيل، ومن يملك delivery status. لا نحتاج تعديل Booking/Payment state machines لمجرد بدء consumer.

### 15.3 Onboarding / interview narrative

ابدأ من أن النظام يفصل **financial truth، booking eligibility، inventory truth، delivery state**. Stripe قد تثبت capture بينما Booking ترفض صلاحية الحجز؛ نسجل capture ثم نعوّض وفق رفض قطعي. Outbox تجعل الحدث ملازمًا لحفظ الحقيقة محليًا. Publisher تحل window بين DB وKafka بأسلوب at-least-once وfencing وordering، ولا تدّعي rollback لأثر خارجي أو exactly-once للنظام كله. الاختبارات الحقيقية تفحص DB commit state وKafka offsets وHTTP concurrency؛ وبعد ذلك تتولى Notification idempotency وأثرها الخارجي المستقل.

### 15.4 Source navigation — repository-relative paths

كل link أدناه ملف فعلي. جذور الكود لتجنب الالتباس بين الأسماء المتكررة:

- Booking Java: `services/booking-service/src/main/java/com/project/bookingservice/`.
- Payment Java: `services/payment-service/src/main/java/com/project/paymentservice/`.
- Booking tests: `services/booking-service/src/test/java/com/project/bookingservice/`.
- Payment tests: `services/payment-service/src/test/java/com/project/paymentservice/`.
- Shared HTTP error mapping: [common-lib/src/main/java/com/project/common/exception/GlobalExceptionHandler.java](../../common-lib/src/main/java/com/project/common/exception/GlobalExceptionHandler.java).
- Flight inventory context: [services/flight-service/src/main/java/com/project/flightservice/service/impl/FlightServiceImpl.java](../../services/flight-service/src/main/java/com/project/flightservice/service/impl/FlightServiceImpl.java), `reserveSeats/releaseSeats`؛ لم نغيّر Flight ضمن Sprint 6.
- Service dependency/test discovery configuration: [Booking pom.xml](../../services/booking-service/pom.xml), [Payment pom.xml](../../services/payment-service/pom.xml).
- Runtime configuration: [Booking application.properties](../../services/booking-service/src/main/resources/application.properties), [Payment application.properties](../../services/payment-service/src/main/resources/application.properties).

**Repository boundaries:** هذا التحديث يوسّع هذا الملف فقط. supporting documents تبقى الأدلة التفصيلية لمصفوفة الفشل والتنفيذ والترحيل. لا Java/test/migration/config/DB/infrastructure change، ولا commit/push أو إعادة تشغيل اختبارات، ضمن جولة التوثيق هذه.

[b-service]: ../../services/booking-service/src/main/java/com/project/bookingservice/service/impl/BookingServiceImpl.java
[b-tx]: ../../services/booking-service/src/main/java/com/project/bookingservice/service/impl/BookingTransactionServiceImpl.java
[b-repo]: ../../services/booking-service/src/main/java/com/project/bookingservice/repository/BookingRepository.java
[b-status]: ../../services/booking-service/src/main/java/com/project/bookingservice/enums/BookingStatus.java
[b-internal]: ../../services/booking-service/src/main/java/com/project/bookingservice/controller/InternalBookingPaymentController.java
[b-flight]: ../../services/booking-service/src/main/java/com/project/bookingservice/client/feign/FeignFlightClient.java
[b-cleanup]: ../../services/booking-service/src/main/java/com/project/bookingservice/scheduler/BookingCleanupJob.java
[b-expiry]: ../../services/booking-service/src/main/java/com/project/bookingservice/service/impl/BookingExpirationServiceImpl.java
[b-factory]: ../../services/booking-service/src/main/java/com/project/bookingservice/outbox/BookingOutboxEventFactory.java
[b-writer]: ../../services/booking-service/src/main/java/com/project/bookingservice/outbox/writer/OutboxWriter.java
[b-store]: ../../services/booking-service/src/main/java/com/project/bookingservice/outbox/publisher/JdbcOutboxPublisherStore.java
[b-claim]: ../../services/booking-service/src/main/java/com/project/bookingservice/outbox/publisher/ClaimedOutboxEvent.java
[b-publisher]: ../../services/booking-service/src/main/java/com/project/bookingservice/outbox/publisher/OutboxPublisher.java
[b-pub-properties]: ../../services/booking-service/src/main/java/com/project/bookingservice/outbox/publisher/OutboxPublisherProperties.java
[b-job]: ../../services/booking-service/src/main/java/com/project/bookingservice/scheduler/OutboxPublisherJob.java
[b-v1]: ../../services/booking-service/src/main/resources/db/migration/V1__baseline_booking_schema.sql
[b-v2]: ../../services/booking-service/src/main/resources/db/migration/V2__create_outbox_events.sql
[b-v3]: ../../services/booking-service/src/main/resources/db/migration/V3__replace_booking_expiry_index.sql
[b-service-test]: ../../services/booking-service/src/test/java/com/project/bookingservice/service/impl/BookingServiceImplTest.java
[b-tx-test]: ../../services/booking-service/src/test/java/com/project/bookingservice/service/impl/BookingTransactionServiceImplTest.java
[b-flight-test]: ../../services/booking-service/src/test/java/com/project/bookingservice/client/feign/FeignFlightClientTest.java
[b-expiry-test]: ../../services/booking-service/src/test/java/com/project/bookingservice/service/impl/BookingExpirationServiceImplTest.java
[b-confirm-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/ConfirmPaymentOutboxIT.java
[b-confirm-serialization-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/ConfirmPaymentOutboxSerializationIT.java
[b-expiry-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/CompleteExpiryOutboxIT.java
[b-cancel-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/CompleteCancellationOutboxIT.java
[b-schema-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/schema/BookingSchemaMigrationIT.java
[b-kafka-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/publisher/OutboxPublisherKafkaIT.java
[b-store-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/publisher/JdbcOutboxPublisherStoreIT.java
[b-disabled-it]: ../../services/booking-service/src/test/java/com/project/bookingservice/outbox/publisher/OutboxPublisherDisabledIT.java
[p-service]: ../../services/payment-service/src/main/java/com/project/paymentservice/service/impl/PaymentServiceImpl.java
[p-tx]: ../../services/payment-service/src/main/java/com/project/paymentservice/service/impl/PaymentTransactionServiceImpl.java
[p-completed]: ../../services/payment-service/src/main/java/com/project/paymentservice/webhook/handler/StripeCheckoutCompletedHandlerImpl.java
[p-verifier]: ../../services/payment-service/src/main/java/com/project/paymentservice/webhook/stripe/StripeWebhookVerifier.java
[p-webhooks]: ../../services/payment-service/src/main/java/com/project/paymentservice/service/impl/StripeWebhookServiceImpl.java
[p-inbox-tx]: ../../services/payment-service/src/main/java/com/project/paymentservice/service/impl/WebhookTransactionServiceImpl.java
[p-inbox-repo]: ../../services/payment-service/src/main/java/com/project/paymentservice/repository/StripeWebhookEventRepository.java
[p-webhook-controller]: ../../services/payment-service/src/main/java/com/project/paymentservice/controller/StripeWebhookController.java
[p-confirm-orchestrator]: ../../services/payment-service/src/main/java/com/project/paymentservice/service/impl/BookingConfirmationOrchestratorImpl.java
[p-refund-service]: ../../services/payment-service/src/main/java/com/project/paymentservice/service/impl/BookingRejectedRefundService.java
[p-stripe]: ../../services/payment-service/src/main/java/com/project/paymentservice/gateway/stripe/StripePaymentGateway.java
[p-refund-client]: ../../services/payment-service/src/main/java/com/project/paymentservice/gateway/stripe/StripeRefundClient.java
[p-factory]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/PaymentOutboxEventFactory.java
[p-writer]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/writer/OutboxWriter.java
[p-jdbc-writer]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/writer/impl/JdbcTemplateOutboxWriter.java
[p-store]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/JdbcOutboxPublisherStore.java
[p-claim]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/ClaimedOutboxEvent.java
[p-publisher]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/OutboxPublisher.java
[p-pub-properties]: ../../services/payment-service/src/main/java/com/project/paymentservice/outbox/publisher/OutboxPublisherProperties.java
[p-job]: ../../services/payment-service/src/main/java/com/project/paymentservice/scheduler/OutboxPublisherJob.java
[p-v1]: ../../services/payment-service/src/main/resources/db/migration/V1__baseline_payment_schema.sql
[p-v2]: ../../services/payment-service/src/main/resources/db/migration/V2__align_payment_status_and_create_outbox.sql
[p-attempt-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/service/impl/PaymentTransactionServiceImplClaimAttemptTest.java
[p-gateway-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/gateway/stripe/StripePaymentGatewayTest.java
[p-amount-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/gateway/stripe/StripeAmountConverterTest.java
[p-refund-gateway-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/gateway/stripe/StripeRefundGatewayTest.java
[p-refund-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/service/impl/BookingRejectedRefundServiceTest.java
[p-confirm-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/service/impl/BookingConfirmationOrchestratorImplTest.java
[p-webhook-test]: ../../services/payment-service/src/test/java/com/project/paymentservice/webhook/StripeWebhookServiceImplTest.java
[p-http-it]: ../../services/payment-service/src/test/java/com/project/paymentservice/webhook/StripeWebhookConcurrencyIT.java
[p-atomic-it]: ../../services/payment-service/src/test/java/com/project/paymentservice/outbox/PaymentOutboxIT.java
[p-schema-it]: ../../services/payment-service/src/test/java/com/project/paymentservice/schema/PaymentSchemaMigrationIT.java
[p-kafka-it]: ../../services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/OutboxPublisherKafkaIT.java
[p-store-it]: ../../services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/JdbcOutboxPublisherStoreIT.java
[p-disabled-it]: ../../services/payment-service/src/test/java/com/project/paymentservice/outbox/publisher/OutboxPublisherDisabledIT.java
