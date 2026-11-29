/*
 * Copyright 2024-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet.servlet.javax;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.ThreadSafe;
import javax.servlet.ServletContext;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpSessionBindingEvent;
import javax.servlet.http.HttpSessionBindingListener;
import javax.servlet.http.HttpSessionContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static java.util.Objects.requireNonNull;

/**
 * Soklet integration implementation of {@link HttpSession}.
 * <p>
 * New sessions snapshot the context timeout (minutes) as an interval in seconds.
 * Nonpositive timeouts mean no expiration; values exceeding the seconds range
 * saturate at {@link Integer#MAX_VALUE}. This adapter stores timeout metadata
 * but does not schedule eviction. Applications own session persistence,
 * expiration checks, and invalidation.
 * <p>
 * Each request retains its own previous-access timestamp, including when other
 * requests use the same session concurrently. Its ID, attributes, timeout,
 * and invalidation are shared by all request views. The session store can
 * read the latest request time from {@link #getSessionStoreHandle()}. Binding
 * and unbinding events use this same handle as their session across requests.
 * <p>
 * Concurrent identical attribute setters share the pre-publication binding notification.
 * Ordinary setters wait up to 200 milliseconds for its result, returning earlier
 * on interruption while preserving the interrupt flag. On timeout or interruption,
 * the pending owner remains responsible for publication and binding notifications;
 * the joining call may return before the attribute is visible. A subsequent replacement or
 * removal supersedes the pending publication, preventing a slow callback from
 * overwriting the newer value or resurrecting a removed attribute. A later setter of
 * that same instance reuses its unfinished binding callback before the publication
 * decision, restoring publication unless another removal or replacement follows. A setter invoked by
 * a binding listener joins without waiting, allowing listener reentry. Listener
 * failures reach the owner and setters that observe its completion before returning.
 * A single failure propagates unchanged. Multiple failures from one operation are reported
 * in an {@link IllegalStateException} with the first failure as its cause and the later failures
 * suppressed in callback order. Binding listeners should avoid locks or other work a concurrent setter may hold.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class SokletHttpSession implements HttpSession {
	private static final long BINDING_WAIT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
	// Listener reentry must not wait for another callback that may depend on it.
	// The outermost callback removes this flag, including on listener failure.
	@NonNull
	private static final ThreadLocal<@Nullable Boolean> BINDING_LISTENER_CALLBACK = new ThreadLocal<>();
	@NonNull
	private static final HttpSessionContext SHARED_HTTP_SESSION_CONTEXT;

	static {
		SHARED_HTTP_SESSION_CONTEXT = SokletHttpSessionContext.fromDefaults();
	}

	@NonNull
	private final State state;
	// Null on the store handle, which reads the shared activity timestamp.
	@Nullable
	private final Instant previousRequestAccessedAt;

	// Every request has its own access timestamp and shares the session's state.
	// The state object is the monitor; listeners execute outside that monitor.
	private static final class State {
		@NonNull
		private volatile UUID sessionId = UUID.randomUUID();
		@NonNull
		private final Map<@NonNull String, @NonNull IdentityHashMap<@NonNull Object, @NonNull PendingBinding>> pendingBindings = new HashMap<>();
		@NonNull
		private final Instant createdAt = Instant.now();
		@NonNull
		private Instant currentAccessedAt = this.createdAt;
		@NonNull
		private final Map<@NonNull String, @NonNull Object> attributes = new ConcurrentHashMap<>();
		@NonNull
		private final ServletContext servletContext;
		private volatile boolean invalidated;
		private volatile int maxInactiveInterval;
		private volatile boolean isNew = true;
		@NonNull
		private final SokletHttpSession storeHandle;

		private State(@NonNull ServletContext servletContext) {
			this.servletContext = requireNonNull(servletContext);
			// ServletContext uses minutes and HttpSession uses seconds.
			this.maxInactiveInterval = (int) Math.min(Integer.MAX_VALUE,
					Math.max(0L, servletContext.getSessionTimeout()) * 60L);
			this.storeHandle = new SokletHttpSession(this, null);
		}
	}

	/**
	 * Creates a session and returns its {@linkplain #getSessionStoreHandle() store handle}.
	 *
	 * @param servletContext the context that owns the session
	 * @return the new session's store handle
	 */
	@NonNull
	public static SokletHttpSession fromServletContext(@NonNull ServletContext servletContext) {
		return new State(servletContext).storeHandle;
	}

	@NonNull
	static SokletHttpSession createForRequest(@NonNull ServletContext servletContext) {
		State state = new State(servletContext);
		return new SokletHttpSession(state, state.createdAt);
	}

	private SokletHttpSession(@NonNull State state, @Nullable Instant previousRequestAccessedAt) {
		this.state = state;
		this.previousRequestAccessedAt = previousRequestAccessedAt;
	}

	/**
	 * Returns the shared handle for persistence and idle-time checks. Its
	 * {@link #getLastAccessedTime()} reports the latest request association, or
	 * creation time until the next request arrives. Reading the handle or its
	 * timestamp does not record a request.
	 *
	 * @return the same store handle for every view of this session
	 * @throws IllegalStateException if the session is invalidated
	 * @since 2.1.0
	 */
	@NonNull
	public SokletHttpSession getSessionStoreHandle() {
		ensureNotInvalidated();
		return this.state.storeHandle;
	}

	void setSessionId(@NonNull UUID sessionId) {
		requireNonNull(sessionId);
		synchronized (this.state) {
			ensureNotInvalidated();
			this.state.sessionId = sessionId;
		}
	}

	@NonNull
	private UUID getSessionId() {
		return this.state.sessionId;
	}

	@NonNull
	private Instant getCreatedAt() {
		return this.state.createdAt;
	}

	@NonNull
	private Map<@NonNull String, @NonNull Object> getAttributes() {
		return this.state.attributes;
	}

	boolean isInvalidated() {
		return this.state.invalidated;
	}

	private void ensureNotInvalidated() {
		if (isInvalidated())
			throw new IllegalStateException("Session is invalidated");
	}

	@Nullable
	SokletHttpSession associateRequest() {
		synchronized (this.state) {
			if (this.state.invalidated)
				return null;
			Instant previous = this.state.currentAccessedAt;
			this.state.currentAccessedAt = Instant.now();
			this.state.isNew = false;
			return new SokletHttpSession(this.state, previous);
		}
	}

	// Implementation of HttpSession methods below:

	@Override
	public long getCreationTime() {
		ensureNotInvalidated();
		return getCreatedAt().toEpochMilli();
	}

	@Override
	@NonNull
	public String getId() {
		return getSessionId().toString();
	}

	@Override
	public long getLastAccessedTime() {
		synchronized (this.state) {
			ensureNotInvalidated();
			return (this.previousRequestAccessedAt == null ? this.state.currentAccessedAt
					: this.previousRequestAccessedAt).toEpochMilli();
		}
	}

	@Override
	@NonNull
	public ServletContext getServletContext() {
		ensureNotInvalidated();
		return this.state.servletContext;
	}

	@Override
	public void setMaxInactiveInterval(int interval) {
		synchronized (this.state) {
			ensureNotInvalidated();
			this.state.maxInactiveInterval = interval;
		}
	}

	@Override
	public int getMaxInactiveInterval() {
		ensureNotInvalidated();
		return this.state.maxInactiveInterval;
	}

	@Override
	@NonNull
	@Deprecated
	public HttpSessionContext getSessionContext() {
		ensureNotInvalidated();
		return SHARED_HTTP_SESSION_CONTEXT;
	}

	@Override
	@Nullable
	public Object getAttribute(@Nullable String name) {
		synchronized (this.state) {
			ensureNotInvalidated();
			return name == null ? null : getAttributes().get(name);
		}
	}

	@Override
	@Nullable
	@Deprecated
	public Object getValue(@Nullable String name) {
		ensureNotInvalidated();
		return getAttribute(name);
	}

	@Override
	@NonNull
	public Enumeration<@NonNull String> getAttributeNames() {
		synchronized (this.state) {
			ensureNotInvalidated();
			return Collections.enumeration(new ArrayList<>(getAttributes().keySet()));
		}
	}

	@Override
	@Deprecated
	public @NonNull String @NonNull [] getValueNames() {
		ensureNotInvalidated();
		List<@NonNull String> valueNames = Collections.list(getAttributeNames());
		return valueNames.toArray(new String[0]);
	}

	@Override
	public void setAttribute(@NonNull String name,
													 @Nullable Object value) {
		requireNonNull(name);

		if (value == null) {
			removeAttribute(name);
			return;
		}

		PendingBinding pendingBinding;
		boolean ownsBinding;
		synchronized (this.state) {
			ensureNotInvalidated();
			if (getAttributes().get(name) == value) {
				supersedePendingBindings(name);
				return;
			}
			IdentityHashMap<Object, PendingBinding> bindings = this.state.pendingBindings.computeIfAbsent(name,
					ignored -> new IdentityHashMap<>());
			pendingBinding = bindings.get(value);
			if (pendingBinding != null && !pendingBinding.decided && pendingBinding.superseded) {
				// A later identical setter wins over the intervening removal or
				// replacement without starting a second pre-publication callback.
				supersedePendingBindings(name);
				pendingBinding.superseded = false;
			}
			if (pendingBinding != null && !pendingBinding.decided
					&& (pendingBinding.owner == Thread.currentThread() || isBindingListenerCallback())) {
				// Reentrant listeners join the restored pending binding instead of
				// recursively delivering valueBound or deadlocking mutual callbacks.
				return;
			}
			// Once publication has been decided, a later setter needs a new operation.
			ownsBinding = pendingBinding == null || pendingBinding.decided;
			if (ownsBinding) {
				supersedePendingBindings(name);
				pendingBinding = new PendingBinding();
				bindings.put(value, pendingBinding);
			}
		}

		if (!ownsBinding) {
			awaitPendingBinding(pendingBinding);
			return;
		}

		BindingFailures failures = new BindingFailures();
		try {
			// Notify before publication, with no state lock held. Identical concurrent
			// setters share this operation instead of delivering a second pre-bind.
			failures.record(notifyBindingListener(name, value, true));
			Object existingValue = null;
			boolean published;
			boolean invalidated;
			synchronized (this.state) {
				pendingBinding.decided = true;
				invalidated = this.state.invalidated;
				published = !invalidated && !pendingBinding.superseded;
				if (published) {
					existingValue = getAttributes().put(name, value);
				}
			}

			if (published) {
				// The replaced object is no longer visible before it is notified.
				if (existingValue != value)
					failures.record(notifyBindingListener(name, existingValue, false));
			} else {
				// Balance the pre-bind without undoing a newer write or invalidation.
				failures.record(notifyBindingListener(name, value, false));
				if (invalidated)
					failures.record(new IllegalStateException("Session is invalidated"));
			}
		} catch (Throwable e) {
			failures.record(e);
		} finally {
			synchronized (this.state) {
				pendingBinding.failure = failures.result();
				pendingBinding.completed = true;
				IdentityHashMap<Object, PendingBinding> bindings = this.state.pendingBindings.get(name);
				if (bindings != null && bindings.remove(value, pendingBinding) && bindings.isEmpty())
					this.state.pendingBindings.remove(name);
				this.state.notifyAll();
			}
		}

		rethrowListenerFailure(failures.result());
	}

	// Called only under the session state lock; retains no history after pending callbacks finish.
	private void supersedePendingBindings(@NonNull String name) {
		IdentityHashMap<Object, PendingBinding> bindings = this.state.pendingBindings.get(name);
		if (bindings != null)
			for (PendingBinding binding : bindings.values())
				binding.superseded = true;
	}

	private static boolean isBindingListenerCallback() {
		if (Boolean.TRUE.equals(BINDING_LISTENER_CALLBACK.get()))
			return true;
		BINDING_LISTENER_CALLBACK.remove();
		return false;
	}

	private void awaitPendingBinding(@NonNull PendingBinding pendingBinding) {
		boolean interrupted = false;
		Throwable failure;
		try {
			synchronized (this.state) {
				long deadline = System.nanoTime() + BINDING_WAIT_TIMEOUT_NANOS;
				while (!pendingBinding.completed && !this.state.invalidated) {
					long remaining = deadline - System.nanoTime();
					if (remaining <= 0)
						break;
					try {
						TimeUnit.NANOSECONDS.timedWait(this.state, remaining);
					} catch (InterruptedException e) {
						interrupted = true;
						break;
					}
				}
				ensureNotInvalidated();
				// A timed-out or interrupted join leaves the owner in charge. Deliver
				// its failure only when completion was observed under the state lock.
				failure = pendingBinding.completed ? pendingBinding.failure : null;
			}
		} finally {
			if (interrupted)
				Thread.currentThread().interrupt();
		}
		rethrowListenerFailure(failure);
	}

	private static final class PendingBinding {
		private final Thread owner = Thread.currentThread();
		private boolean decided;
		private boolean superseded;
		private boolean completed;
		@Nullable
		private Throwable failure;
	}

	@Override
	@Deprecated
	public void putValue(@NonNull String name,
											 @NonNull Object value) {
		requireNonNull(name);
		requireNonNull(value);

		ensureNotInvalidated();
		setAttribute(name, value);
	}

	@Override
	public void removeAttribute(@NonNull String name) {
		requireNonNull(name);

		Object existingValue;
		synchronized (this.state) {
			ensureNotInvalidated();
			supersedePendingBindings(name);
			existingValue = getAttributes().remove(name);
		}

		rethrowListenerFailure(notifyBindingListener(name, existingValue, false));
	}

	@Override
	@Deprecated
	public void removeValue(@NonNull String name) {
		requireNonNull(name);

		ensureNotInvalidated();
		removeAttribute(name);
	}

	@Override
	public void invalidate() {
		Map<@NonNull String, @NonNull Object> removedAttributes;
		synchronized (this.state) {
			ensureNotInvalidated();
			removedAttributes = Map.copyOf(getAttributes());
			getAttributes().clear();
			this.state.invalidated = true;
			this.state.notifyAll();
		}

		BindingFailures failures = new BindingFailures();
		for (Map.Entry<@NonNull String, @NonNull Object> entry : removedAttributes.entrySet())
			failures.record(notifyBindingListener(entry.getKey(), entry.getValue(), false));

		rethrowListenerFailure(failures.result());
	}

	// One accumulator belongs to one attribute change or session invalidation.
	private static final class BindingFailures {
		@Nullable
		private Throwable first;
		@Nullable
		private IllegalStateException aggregate;

		private void record(@Nullable Throwable failure) {
			if (failure == null)
				return;
			if (this.first == null) {
				this.first = failure;
				return;
			}
			if (this.aggregate == null)
				this.aggregate = new IllegalStateException("Multiple failures during a session binding operation", this.first);
			this.aggregate.addSuppressed(failure);
		}

		@Nullable
		private Throwable result() {
			return this.aggregate == null ? this.first : this.aggregate;
		}
	}

	@Nullable
	private Throwable notifyBindingListener(@NonNull String name, @Nullable Object value, boolean bound) {
		if (!(value instanceof HttpSessionBindingListener))
			return null;

		Boolean previousCallback = BINDING_LISTENER_CALLBACK.get();
		BINDING_LISTENER_CALLBACK.set(Boolean.TRUE);
		try {
			HttpSessionBindingEvent event = new HttpSessionBindingEvent(this.state.storeHandle, name, value);
			if (bound)
				((HttpSessionBindingListener) value).valueBound(event);
			else
				((HttpSessionBindingListener) value).valueUnbound(event);
		} catch (Throwable e) {
			return e;
		} finally {
			if (previousCallback == null)
				BINDING_LISTENER_CALLBACK.remove();
			else
				BINDING_LISTENER_CALLBACK.set(previousCallback);
		}

		return null;
	}

	@SuppressWarnings("unchecked")
	private <T extends Throwable> void rethrowListenerFailure(@Nullable Throwable failure) throws T {
		// A listener can throw a checked Throwable through a generic/sneaky throw.
		// Preserve that failure just as we preserve RuntimeException and Error.
		if (failure != null)
			throw (T) failure;
	}

	@Override
	public boolean isNew() {
		ensureNotInvalidated();
		return this.state.isNew;
	}
}
