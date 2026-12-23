package com.tomato.live.orders;

import com.tomato.live.orders.entity.OrderStateMachine;
import com.tomato.live.orders.entity.OrderStatus;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class OrderStateMachineTest {

    @ParameterizedTest
    @CsvSource({
            "PLACED, ACCEPTED, true",
            "PLACED, CANCELLED, true",
            "PLACED, READY, false",
            "PLACED, PICKED_UP, false",
            "PLACED, DELIVERED, false",
            "PLACED, PLACED, false",

            "ACCEPTED, READY, true",
            "ACCEPTED, CANCELLED, true",
            "ACCEPTED, PLACED, false",
            "ACCEPTED, ACCEPTED, false",
            "ACCEPTED, PICKED_UP, false",
            "ACCEPTED, DELIVERED, false",

            "READY, PICKED_UP, true",
            "READY, CANCELLED, true",
            "READY, PLACED, false",
            "READY, ACCEPTED, false",
            "READY, READY, false",
            "READY, DELIVERED, false",

            "PICKED_UP, DELIVERED, true",
            "PICKED_UP, CANCELLED, false",
            "PICKED_UP, PLACED, false",
            "PICKED_UP, ACCEPTED, false",
            "PICKED_UP, READY, false",
            "PICKED_UP, PICKED_UP, false",

            "DELIVERED, PLACED, false",
            "DELIVERED, ACCEPTED, false",
            "DELIVERED, READY, false",
            "DELIVERED, PICKED_UP, false",
            "DELIVERED, DELIVERED, false",
            "DELIVERED, CANCELLED, false",

            "CANCELLED, PLACED, false",
            "CANCELLED, ACCEPTED, false",
            "CANCELLED, READY, false",
            "CANCELLED, PICKED_UP, false",
            "CANCELLED, DELIVERED, false",
            "CANCELLED, CANCELLED, false"
    })
    void verifiesCompleteTransitionMatrix(OrderStatus from, OrderStatus to, boolean expectedAllowed) {
        assertThat(OrderStateMachine.canTransition(from, to)).isEqualTo(expectedAllowed);
    }
}