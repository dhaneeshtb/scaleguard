package com.scaleguard.server.http.utils;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class ThreadPinningTest {

    @Test
    public void parsesLinuxCpuLists() {
        assertEquals(List.of(0, 1, 2, 3), ThreadPinning.parseCpuList("0-3"));
        assertEquals(List.of(0, 2, 4, 5, 6, 9), ThreadPinning.parseCpuList(" 0,2,4-6, 9\n"));
        assertEquals(List.of(7), ThreadPinning.parseCpuList("7"));
        assertEquals(List.of(), ThreadPinning.parseCpuList(""));
    }
}
