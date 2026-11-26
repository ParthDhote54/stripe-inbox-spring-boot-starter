# Stripe Checkout sandbox release check

Use a clean checkout of the candidate SHA, PowerShell 7, Java 21, Maven, Docker, Stripe CLI and an authorized Stripe sandbox. The app requires a sandbox API key and the signing secret of the selected listener or destination. Keep secrets, Checkout URLs, payloads and customer data out of release evidence.

The sample accepts signed snapshot events at POST `/stripe/webhook`. It handles Checkout completion, asynchronous success and asynchronous failure for the platform account. It has no Checkout creation endpoint. This check creates a Session through the Stripe API and inserts the corresponding sample order before payment. Fulfillment verifies the Session ID, both order reference fields, mode, amount, currency and Stripe customer.

## Prepare the isolated database and endpoint

```powershell
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
git rev-parse HEAD
mvn -pl sample-checkout-app -am '-DskipTests' package --batch-mode
$db = 'stripe-release-' + [guid]::NewGuid().ToString('N')
docker run -d --rm --name $db -e POSTGRES_DB=stripe_release -e POSTGRES_USER=release_fixture -e POSTGRES_PASSWORD=local_release_fixture -p 127.0.0.1::5432 postgres:16-alpine
$dbPort = (docker port $db 5432/tcp) -replace '^.*:', ''
$env:SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:$dbPort/stripe_release"
$env:SPRING_DATASOURCE_USERNAME = 'release_fixture'
$env:SPRING_DATASOURCE_PASSWORD = 'local_release_fixture'
$env:SERVER_ADDRESS = '127.0.0.1'
$env:SERVER_PORT = '18080'
if (-not $env:STRIPE_TEST_API_KEY) {
    $env:STRIPE_TEST_API_KEY = Read-Host 'Sandbox secret API key' -MaskInput
}
if ($env:STRIPE_TEST_API_KEY -notmatch '^sk_test_[A-Za-z0-9]+$') {
    throw 'An authorized Stripe sandbox secret key is required'
}
```

Choose a delivery path before creating the Session.

- For local forwarding, run this command in another terminal logged into the same sandbox. Keep the listener running and use its signing secret. [Stripe CLI listen](https://docs.stripe.com/cli/listen).

  ```powershell
  stripe listen --events 'checkout.session.completed,checkout.session.async_payment_succeeded,checkout.session.async_payment_failed' --forward-to http://127.0.0.1:18080/stripe/webhook
  ```

- For actual Stripe redelivery, use an authorized, reachable **test** webhook destination configured for those three snapshot events. Forward it to the candidate's webhook and use its signing secret. Use a destination you are authorized to operate. [Stripe manual webhook retries](https://docs.stripe.com/webhooks#manual-retries).

Wait for `docker exec $db pg_isready -U release_fixture -d stripe_release` to succeed. Start the sample and wait for Flyway and scheduler startup before proceeding.

```powershell
$env:STRIPE_WEBHOOK_SECRET = Read-Host 'Sandbox webhook signing secret' -MaskInput
if ($env:STRIPE_WEBHOOK_SECRET -notmatch '^whsec_[A-Za-z0-9]+$') { throw 'Missing signing secret' }
$env:SPRING_APPLICATION_JSON = @{ stripe = @{ inbox = @{
    'stripe-api-key' = $env:STRIPE_TEST_API_KEY
    'scheduler-execution-enabled' = $true
} } } | ConvertTo-Json -Compress -Depth 5
$app = Start-Process -FilePath java -ArgumentList @('-jar','sample-checkout-app/target/sample-checkout-app-0.1.0-SNAPSHOT.jar') -NoNewWindow -PassThru
```

## Create and fulfill one Checkout Session

```powershell
function Invoke-ReleaseSql([string] $Sql) {
    docker exec $db psql -XAt -v ON_ERROR_STOP=1 -U release_fixture -d stripe_release -c $Sql
}
$stripeAuth = @{ Authorization = "Bearer $($env:STRIPE_TEST_API_KEY)" }
function New-ReleaseCheckout([ValidateSet('card','us_bank_account')][string] $Method) {
    $order = [guid]::NewGuid().ToString()
    $params = @{
        mode = 'payment'
        'payment_method_types[0]' = $Method
        customer_creation = 'always'
        client_reference_id = $order
        'metadata[order_id]' = $order
        'line_items[0][quantity]' = 1
        'line_items[0][price_data][currency]' = 'usd'
        'line_items[0][price_data][unit_amount]' = 1200
        'line_items[0][price_data][product_data][name]' = 'Stripe Inbox release fixture'
        success_url = 'http://127.0.0.1:18080/checkout-test-return'
        cancel_url = 'http://127.0.0.1:18080/checkout-test-cancel'
    }
    $session = Invoke-RestMethod -Method Post -Uri 'https://api.stripe.com/v1/checkout/sessions' -Headers $stripeAuth -ContentType 'application/x-www-form-urlencoded' -Body $params
    if ($session.livemode -ne $false -or $session.id -notmatch '^cs_test_[A-Za-z0-9]+$') {
        throw 'Unexpected Checkout mode or identifier'
    }
    $null = Invoke-ReleaseSql @"
INSERT INTO orders (id, order_number, checkout_session_id, customer_email, amount_cents,
                    currency, status, created_at, payment_status, livemode)
VALUES ('$order', 'release-$order', '$($session.id)', 'checkout@example.invalid',
        1200, 'usd', 'PENDING', clock_timestamp(), 'unpaid', false)
"@
    $session
}
$session = New-ReleaseCheckout card
Start-Process $session.url
```

Complete Checkout with Stripe's sandbox success card and synthetic details. This sample has no handler for the browser return URL. Observe delivery and fulfillment through the webhook and database. [Stripe sandbox payment data](https://docs.stripe.com/testing).

```powershell
$sessionId = $session.id
$deadline = (Get-Date).AddMinutes(2)
do {
    $outcome = Invoke-ReleaseSql @"
SELECT i.status, i.attempt_count, i.lease_generation, o.status, o.payment_status,
       (SELECT count(*) FROM entitlements WHERE checkout_session_id = i.resource_id),
       (SELECT count(*) FROM scheduled_tasks WHERE task_name = 'stripe-inbox-process-event'
          AND task_instance = i.id::text)
FROM stripe_inbox_events i JOIN orders o ON o.checkout_session_id = i.resource_id
WHERE i.stripe_account_id = '_platform_' AND NOT i.livemode
  AND i.resource_id = '$sessionId' AND i.event_type = 'checkout.session.completed'
"@
    if ($outcome -eq 'COMPLETED|1|1|FULFILLED|paid|1|0') { break }
    Start-Sleep -Seconds 2
} while ((Get-Date) -lt $deadline)
if ($outcome -ne 'COMPLETED|1|1|FULFILLED|paid|1|0') { throw "Unexpected outcome: $outcome" }
$providerEvent = Invoke-ReleaseSql @"
SELECT stripe_event_id FROM stripe_inbox_events
WHERE stripe_account_id = '_platform_' AND NOT livemode AND resource_id = '$sessionId'
  AND event_type = 'checkout.session.completed'
"@
if ($providerEvent -notmatch '^evt_[A-Za-z0-9]+$') { throw 'Expected one original provider event' }
```

For the registered sandbox destination, set `$endpointId` to its ID and run `stripe events resend $providerEvent "--webhook-endpoint=$endpointId"` from a CLI logged into the same sandbox. Wait for the same event's second successful delivery in Stripe before checking the database.

```powershell
$dedup = Invoke-ReleaseSql @"
SELECT count(*), max(attempt_count), min(status),
       (SELECT count(*) FROM entitlements WHERE checkout_session_id = '$sessionId')
FROM stripe_inbox_events
WHERE stripe_account_id = '_platform_' AND NOT livemode AND stripe_event_id = '$providerEvent'
"@
if ($dedup -ne '1|1|COMPLETED|1') { throw "Unexpected duplicate result: $dedup" }
```

The local CLI listener can verify real forwarding. Provider resend uses a registered destination. Fixture coverage verifies duplicate handling until a second actual delivery is recorded.

## Delayed payments and evidence

If the sandbox supports US ACH Direct Debit in Checkout, call `New-ReleaseCheckout us_bank_account` for separate success and closed-account scenarios. Use Stripe's documented test scenarios. Query each Session's completed and asynchronous events. If the worker observes the completed Session as unpaid, expect IGNORED and zero grants at that point. When async success arrives and retrieval reports paid, expect COMPLETED and one entitlement. For the failing Session, expect an async failure event and zero entitlements. If the completed event first sees already-settled payment, record that ordering and leave the unpaid observation pending. `CheckoutProcessingIntegrationTest.paymentStateControlsEntitlement` covers both paths with fixtures. [Stripe ACH Checkout test scenarios](https://docs.stripe.com/payments/ach-direct-debit/accept-a-payment?payment-ui=checkout#test-your-integration).

Record the candidate SHA, Java and SDK versions, event API version, delivery method, redacted delivery references, HTTP outcomes and safe counts. Keep any unobserved cases pending. Close the CLI listener after the run. Clean up the isolated app and database, then clear the credentials from the session.

```powershell
Stop-Process -Id $app.Id
docker stop $db
Remove-Item Env:STRIPE_TEST_API_KEY, Env:STRIPE_WEBHOOK_SECRET, Env:SPRING_APPLICATION_JSON
Remove-Variable stripeAuth
```
