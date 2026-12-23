# Notify SettingStore subscribers outside its monitor

## Goals

- Two stores whose subscribers write each other never deadlock, on the JVM and on Native.

## Background

- `SettingStore` holds its monitor during updates so that saves follow the order of updates and a reload can't revert a newer update. It also called subscribers there.
- Reproduced on main: two stores deadlock through `update`, `clear`, and reload. A `join` of two stores deadlocks with a third thread. A write also waits for another thread's slow subscriber.

## Design

Lane: Express. A bug fix with a clear diagnosis. The stored format and location don't change.

- Under the monitor: compute the new value, save it, store it, and queue its delivery. After releasing the monitor: call the subscribers.
- Queueing in the same locked step keeps deliveries in the order of updates.
- The value is now saved before subscribers see it. It was saved afterwards. A write that returns has been saved, even while another thread delivers.
- `RxVar` keeps its behavior. It gains an internal way to store now and deliver later.
- An updater function still runs under the monitor, since a read-modify-write must be atomic. An updater that writes another store can still deadlock.

## Alternatives and Why Not?

- **Deliver first, then save outside the monitor.** Saves could then land out of order.
- **A separate lock for saves only.** A reload could then read old data and revert a newer update.
