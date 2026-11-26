# Claims to tests

Execution counts and remaining limits are recorded in the [Phase 4 acceptance report](SOL-FINAL-PHASE-4-ENGINEERING-DECISION.md) and the [Phase 5 ownership review](PHASE-5-OWNERSHIP-REVIEW.md). A test name here maps a claim to code. Consult the relevant report for the result of a specific run.

| Claim | Test class / method |
|---|---|
| Composite provider identity normalization | ProviderEventIdentityTest |
| Database duplicate protection under concurrency | StripeInboxRepositoryIntegrationTest.concurrentDuplicateDeliveryRaceSafety |
| Real scheduler commit/rollback participation | T06AtomicRollbackIntegrationTest, both cases |
| Production Spring transaction path | ProductionIngestionAtomicityTest.productionBeanCommitsBothAndReturnsPersistedDuplicateIdentity |
| Rollback after actual scheduler insert | ProductionIngestionAtomicityTest.failureAfterRealSchedulerInsertRollsBackBoth |
| Scheduler DB failure rolls back inbox | ProductionIngestionAtomicityTest.schedulerDatabaseFailureRollsBackInboxInsert |
| Bounded ingress and HTTP outcomes | StripeWebhookControllerTest |
| Signature rotation, stale/tampered payload and malformed components | WebhookSignatureVerifierTest |
| Unsupported classification/auditing and duplicate task suppression | EventClassifierTest, StripeInboxIngestionIntegrationTest |
| Schema migration | FlywayMigrationIntegrationTest, sample startup/fulfillment tests through V102 |
| Static and production staging definitions fail safely | UnfinishedWorkerSafetyTest |
| Missing worker dependencies fail explicit execution startup | StripeInboxAutoConfigurationTest.explicitlyRequestedExecutionFailsWithoutWorkerDependencies |
| Production engine registration/startup | SchedulerActivationIntegrationTest |
| SDK field projection, explicit request policy, transaction rejection and failure classes | StripeCheckoutSessionGatewayTest |
| Paid/unpaid, async success/failure | CheckoutProcessingIntegrationTest.paymentStateControlsEntitlement |
| Multiple provider IDs, terminal replay and no regression | CheckoutProcessingIntegrationTest.distinctEventsAndDuplicateExecutionGrantOneEntitlementWithoutRegression |
| Recoverable Stripe failure and accurate claim counting | CheckoutProcessingIntegrationTest.transientStripeFailureIsRecoverableAndAttemptCountIncrementsOncePerClaim |
| Atomic merchant/inbox outcome rollback | CheckoutProcessingIntegrationTest.outcomeWriteFailureRollsBackMerchantWrites |
| Reference/metadata/amount/currency/customer/mode/status/Session mismatch rejection | CheckoutProcessingIntegrationTest.mismatchedAuthoritativeSessionNeverGrants |
| Browser/webhook concurrent convergence | CheckoutProcessingIntegrationTest.browserAndWebhookConvergeConcurrentlyAndTokenIsOrderBound |
| Browser HTTP authorization and stored Session identity | CheckoutProcessingIntegrationTest.browserEndpointRequiresCapabilityAndUsesStoredSession |
| Dead-execution revival and terminal replay across scheduler restart | CheckoutProcessingIntegrationTest.realSchedulerRecoversClaimAndRemovesTaskThenRestartDoesNotDuplicate |
| Engine failure reaches durable DEAD and cleans up at budget | CheckoutProcessingIntegrationTest.engineFailureExhaustsBudgetAndPersistsDeadBeforeCleanup |
| Retrieval outside transaction / ambient entry rejection | gateway callback assertions, CheckoutProcessingIntegrationTest.ambientTransactionIsRejectedBeforeClaimOrStripeRequest |
| Missing/ignored records avoid retrieval | CheckoutProcessingIntegrationTest.missingAndIgnoredRecordsDoNotInvokeStripe |
| Superseded attempt cannot overwrite newer outcome | CheckoutProcessingIntegrationTest.supersededAttemptCannotOverwriteCompletedOutcome |
| Free Session requires zero-cost order | CheckoutProcessingIntegrationTest.noPaymentRequiredOnlyFulfillsZeroAmountOrder |
| Entitlement database uniqueness | CheckoutEntitlementIdempotencyIntegrationTest |

Phase 4 evidence:

| Claim | Test class / method |
|---|---|
| Delay bounds, overflow and config validation | CheckoutRetryPolicyTest; StripeInboxAutoConfigurationTest.invalidRetrySettingsFailAtStartup |
| Upgrade starter V3 preserves counts/unknown legacy timestamps | BoundedRetryMigrationIntegrationTest |
| Upgrade existing merchant V102 with explicit out-of-order policy | Phase4UpgradeIntegrationTest |
| Safe provider statuses and no raw cause chains | StripeCheckoutSessionGatewayTest; CheckoutRetryPolicyTest |
| Real maximum-wrapper removal-first failure reproduction | Phase4RetryIntegrationTest.pinnedMaxWrapperRemovesBeforeItsFailingExhaustionCallback |
| Failure persisting DEAD retains task without extra business work | Phase4RetryIntegrationTest.failureToPersistDeadRetainsInstructionAndNeverAdmitsExtraBusinessWork |
| Actual failed reschedule preserves picked instruction and due | Phase4RetryIntegrationTest.failedRescheduleLeavesPickedTaskAndDurableDueForRecovery |
| Limits and last allowed success | Phase4RetryIntegrationTest.finalAllowedSuccessAndFinalFailureHavePreciseBounds |
| Early delivery/revival respects persisted due, no double-count | Phase4RetryIntegrationTest.earlyDeliveryAndDeadRevivalReuseDueWithoutChargingAnotherReservation |
| Real transient database lock errors before claim and during TX3 | Phase4RetryIntegrationTest.transientDatabaseLockFailureBeforeClaimConsumesNoReservation; transientDatabaseFailureDuringFulfillmentRollsBackAndCanRecover |
| Post-commit acknowledgement uncertainty preserves committed state | Phase4RetryIntegrationTest.uncertainClaimCommitIsNotRefundedAndCannotBypassLimit; uncertainFulfillmentCommitNeverOverwritesCommittedSuccess |
| Concurrent reservation cap and stale failure protection | Phase4RetryIntegrationTest.concurrentReservationsNeverExceedBudgetAndStaleFailuresCannotOverwriteDead |
| Temporary merchant readiness recovers | Phase4RetryIntegrationTest.absentMerchantOrderRetriesThenConvergesWhenReady |
| Malformed/orphan retention and safe application diagnostics | Phase4RetryIntegrationTest.malformedAndOrphanTasksAreRetainedWithoutBusinessReservations |
| Legacy high counts not reset; redelivery/replay cannot reopen DEAD | Phase4RetryIntegrationTest.existingHighCountsAreNotResetAndProviderIdentityCannotReactivateDead |
| Real child-JVM kill/restart, four durable boundary cases | Phase4ProcessTerminationIntegrationTest with test-only Phase4ProcessWorker |

Phase 5 evidence is in `Phase5OwnershipIntegrationTest`:

| Claim | Test method |
|---|---|
| A resumed success cannot enter fulfillment after takeover | `resumedSuccessCannotFulfillAfterAnotherJvmCompletes` |
| A resumed failure preserves the newer due, diagnostics and task | `resumedFailureCannotOverwriteNewerRetryOrChangeItsTask` |
| A delayed dead callback cannot add due to a newer claim | `delayedDeadCallbackCannotSetDueOnNewerProcessingGeneration` |
| Recovery waits for a held lock, then proceeds after commit or rollback | `openFulfillmentTransactionBlocksRecoveryUntilItResolves` |
| A failed DEAD write retains the exhausted instruction without more business work | `failedExhaustedRecoveryRetainsTaskWithoutAdditionalRetrieval` |
| Independent event claims converge on one entitlement | `overlappingDifferentProviderEventsCompleteWithOneEntitlement` |

Release evidence remains pending for hosted Linux CI, live Stripe E2E and production rollout. Coverage of network, storage and platform failures is limited to the conditions described in the reports.
