package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ParametersTest {

    private static final long CONTEXT = 7;
    private static final int ERROR_CODE = 40;

    /** The calls that applying makes, as "context id=value". */
    private static List<String> apply(Parameters parameters) {
        List<String> calls = new ArrayList<>();
        parameters.applyTo(CONTEXT, (context, id, value) -> {
            calls.add(context + " " + id + "=" + value);
            return 0;
        });
        return calls;
    }

    @Test
    void thereAreNoParametersAtFirst() {
        assertEquals(Arrays.asList(), apply(Parameters.NONE));
    }

    @Test
    void theParametersAreAppliedInTheOrderInWhichTheyWereFirstSet() {
        Parameters parameters = Parameters.NONE.copyWith(100, 1).copyWith(200, 2).copyWith(100, 3);

        assertEquals(Arrays.asList("7 100=3", "7 200=2"), apply(parameters));
    }

    @Test
    void settingAValueLeavesTheEarlierParametersAsTheyWere() {
        Parameters earlier = Parameters.NONE.copyWith(100, 1);

        earlier.copyWith(100, 2).copyWith(200, 3);

        assertEquals(Arrays.asList("7 100=1"), apply(earlier));
    }

    @Test
    void aValueThatZstdRefusesStopsTheRest() {
        Parameters parameters = Parameters.NONE.copyWith(100, 1).copyWith(200, 2);
        List<Integer> ids = new ArrayList<>();

        ZstdException e = assertThrows(ZstdException.class, () -> parameters.applyTo(CONTEXT, (context, id, value) -> {
            ids.add(id);
            return -ERROR_CODE;
        }));

        assertEquals(ERROR_CODE, e.getErrorCode());
        assertEquals(Arrays.asList(100), ids);
    }
}
