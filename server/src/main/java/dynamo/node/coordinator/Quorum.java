package dynamo.node.coordinator;

import dynamo.net.Deadline;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Waits until enough of several answers have arrived. Answers that come later are ignored. */
final class Quorum<T> {
    private final int required;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final List<T> answers = new ArrayList<>();
    private int outstanding;

    Quorum(int required) {
        this.required = required;
    }

    /** Adds an answer that is still on its way. Add all of them before waiting. */
    void expect(CompletableFuture<? extends T> answer) {
        lock.lock();
        try {
            outstanding++;
        } finally {
            lock.unlock();
        }
        answer.whenComplete((value, failure) -> {
            lock.lock();
            try {
                outstanding--;
                if (failure == null) {
                    answers.add(value);
                }
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        });
    }

    /**
     * Waits for the required number of answers, until the deadline, or until too few can still arrive.
     *
     * @return the answers so far; fewer than required means that the request failed
     */
    List<T> await(Deadline deadline) {
        lock.lock();
        try {
            while (answers.size() < required && answers.size() + outstanding >= required && !deadline.expired()) {
                changed.await(Math.min(deadline.remainingMillis(), 60_000), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
        return answers();
    }

    private List<T> answers() {
        lock.lock();
        try {
            return List.copyOf(answers);
        } finally {
            lock.unlock();
        }
    }
}
