package com.aiassistant.contracts.reminder;


public interface DeliveryPort {
    void deliver(DeliveryRequest request);
}
