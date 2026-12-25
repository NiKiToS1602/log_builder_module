package ru.clearbarn.logbuilder;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.test.web.servlet.ResultActions;

final class ConcurrentRequests {
    private ConcurrentRequests() {}

    static List<Integer> statuses(Callable<ResultActions> first, Callable<ResultActions> second) throws Exception {
        var barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> execute(barrier, first));
            var b = pool.submit(() -> execute(barrier, second));
            return List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)).stream().sorted().toList();
        }
    }

    private static int execute(CyclicBarrier barrier, Callable<ResultActions> request) throws Exception {
        barrier.await(10, TimeUnit.SECONDS);
        return request.call().andReturn().getResponse().getStatus();
    }
}
