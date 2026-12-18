/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.util.concurrent.atomic.AtomicBoolean;

/** Cooperative cancellation and suspend/resume state for one worker job. */
public final class JobControl {

    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Object monitor = new Object();
    private boolean suspended;

    /** Throws {@link CancelledException} when cancellation was requested. */
    public void checkpoint() {
        synchronized (monitor) {
            while (suspended && !cancelled.get()) {
                try {
                    monitor.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
        }
        if (cancelled.get()) {
            throw new CancelledException();
        }
    }

    public void requestCancel() {
        cancelled.set(true);
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }

    public void suspend() {
        synchronized (monitor) {
            suspended = true;
        }
    }

    public void resume() {
        synchronized (monitor) {
            suspended = false;
            monitor.notifyAll();
        }
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public boolean isSuspended() {
        synchronized (monitor) {
            return suspended;
        }
    }

    /** Clears a previous cancellation/suspension before a new hook-triggered run. */
    public void reset() {
        cancelled.set(false);
        synchronized (monitor) {
            suspended = false;
            monitor.notifyAll();
        }
    }

    /** Raised when a job is cancelled through the MicroVM runtime hook or locally. */
    public static final class CancelledException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CancelledException() {
            super("job cancelled");
        }
    }
}