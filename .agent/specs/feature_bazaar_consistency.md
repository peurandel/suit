# Feature Spec: Bazaar Consistency, Immediate Delivery, and Settlement Inbox

## Scope
- Harden balance, order, fill, cancellation, and settlement concurrency.
- Keep maker orders active and matchable while their owners are offline.
- Deliver taker results immediately and maker results through a clickable trade log.
- Reject an instant buy before matching when its full request cannot fit.

## Functional requirements
- [x] Each fill persists an immutable trade with maker, taker, side, quantity, price, and timestamp.
- [x] Offline makers match identically to online makers.
- [x] Instant buyers pay and receive filled items immediately; exceptional undelivered remainder enters the inbox.
- [x] Instant sellers surrender filled items and receive coins immediately.
- [x] Maker proceeds and cancellation refunds create claimable settlements.
- [x] Players can list settlement history, claim one available entry, or claim all possible entries.
- [x] A completed settlement remains visible as history.
- [x] Instant buy requires capacity for the full requested quantity before any DB mutation.

## Concurrency and recovery
- [x] Matching and cancellation serialize on PostgreSQL order rows.
- [x] Balance changes serialize on the user row.
- [x] Settlement reservation is conditional on owner and AVAILABLE status.
- [x] Item settlement delivery uses AVAILABLE, DELIVERING, and DELIVERED states.
- [x] Failed immediate delivery is retained without dropping; ambiguous post-inventory/pre-ack crashes remain `DELIVERING` for manual audit rather than automatic reissue.

## UX
- `/bazaar history` opens a server-side sgui trade log.
- `/bazaar claim` remains as a compatibility path for claim-all.
- GUI entries show item, quantity/coins, reason, order/trade reference, timestamp, and state.
- Click claims one entry; a dedicated button claims all currently deliverable entries.

