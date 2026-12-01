package com.sentinel;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

@Component
class ShipmentLocks {
    private final ConcurrentHashMap<String, ShipmentLock> locks = new ConcurrentHashMap<>();

    <T> T withLock(String shipmentId, Supplier<T> operation) {
        ShipmentLock lock = locks.compute(shipmentId, (id, existing) -> {
            ShipmentLock active = existing == null ? new ShipmentLock() : existing;
            active.participants++;
            return active;
        });

        try {
            synchronized (lock) {
                return operation.get();
            }
        } finally {
            locks.compute(shipmentId, (id, existing) -> --lock.participants == 0 ? null : lock);
        }
    }

    private static class ShipmentLock {
        private int participants;
    }
}
