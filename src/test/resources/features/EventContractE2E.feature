Feature: Event contract verification with W3C trace context

  # Contract v1 (src/main/resources/event-contracts/v1) plus declared domain semantics:
  # at-least-once delivery (dedup by eventId), ordering per key only, HTTP 2xx -> exactly one promised event,
  # client -> account -> transaction links, and one trace from HTTP request to consumer span.
  # The capture is stored in replay format under target/event-contract/live/ for offline ReplayGate runs.

  @EventContract
  @BusinessFlow
  Scenario: Client account transaction chain satisfies event contract v1 with W3C trace context
    Given I send POST request to get Authorization Token
    And I start an event contract capture for the client, account and transaction topics
    When I run the client account transaction chain through the API with W3C trace context
    Then the captured chain should satisfy event contract v1
