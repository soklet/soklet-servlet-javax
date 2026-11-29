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

import com.soklet.HttpMethod;
import com.soklet.Request;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpSessionBindingEvent;
import javax.servlet.http.HttpSessionBindingListener;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/*
 * Session invalidation should prevent further attribute access.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class SessionInvalidationTests {
	@Test
	public void nullAttributeNameIsAbsentUntilSessionInvalidation() {
		HttpSession session = SokletHttpServletRequest.withRequest(Request.fromPath(HttpMethod.GET, "/x"))
				.build().getSession(true);
		Assertions.assertNull(session.getAttribute(null));
		Assertions.assertNull(session.getValue(null));
		session.invalidate();
		Assertions.assertThrows(IllegalStateException.class, () -> session.getAttribute(null));
		Assertions.assertThrows(IllegalStateException.class, () -> session.getValue(null));
	}

	@Test
	public void sessionAccessTimeAdvancesOnceWhenAnotherRequestArrives() throws InterruptedException {
		Request request = Request.fromPath(HttpMethod.GET, "/session");
		HttpServletRequest first = SokletHttpServletRequest.withRequest(request).build();
		HttpSession session = first.getSession();
		SokletHttpSession stored = ((SokletHttpSession) session).getSessionStoreHandle();
		long created = session.getCreationTime();
		Assertions.assertEquals(created, stored.getLastAccessedTime());
		Thread.sleep(20);
		Assertions.assertSame(session, first.getSession(false));
		Assertions.assertEquals(created, session.getLastAccessedTime());
		Assertions.assertTrue(session.isNew());

		long secondStart = System.currentTimeMillis();
		HttpServletRequest second = SokletHttpServletRequest.withRequest(request).httpSession(stored).build();
		long secondEnd = System.currentTimeMillis();
		HttpSession secondView = second.getSession(false);
		Assertions.assertFalse(secondView.isNew());
		Assertions.assertEquals(created, secondView.getLastAccessedTime());
		long secondAccess = stored.getLastAccessedTime();
		Assertions.assertSame(stored, ((SokletHttpSession) secondView).getSessionStoreHandle());

		HttpServletRequest third = SokletHttpServletRequest.withRequest(request).httpSession(secondView).build();
		HttpSession thirdView = third.getSession();
		long previous = thirdView.getLastAccessedTime();
		Assertions.assertEquals(secondAccess, previous);
		Assertions.assertTrue(previous >= secondStart && previous <= secondEnd);
		Assertions.assertTrue(previous > created);
		Assertions.assertSame(thirdView, third.getSession(false));
		Assertions.assertSame(secondView, second.getSession());
		Assertions.assertEquals(created, second.getSession().getLastAccessedTime());
		Assertions.assertEquals(created, first.getSession().getLastAccessedTime());

		secondView.setAttribute("color", "blue");
		Assertions.assertEquals("blue", thirdView.getAttribute("color"));
		Assertions.assertEquals(third.changeSessionId(), secondView.getId());
		thirdView.setMaxInactiveInterval(17);
		Assertions.assertEquals(17, secondView.getMaxInactiveInterval());
		secondView.invalidate();
		Assertions.assertNull(first.getSession(false));
		Assertions.assertNull(third.getSession(false));
		Assertions.assertThrows(IllegalStateException.class, thirdView::getLastAccessedTime);
		Assertions.assertThrows(IllegalStateException.class, stored::getLastAccessedTime);
		Assertions.assertThrows(IllegalStateException.class, ((SokletHttpSession) session)::getSessionStoreHandle);
	}

	@Test
	public void factoryHandleTracksLatestRequestEvenWhenEarlierViewsAreRetained() throws InterruptedException {
		SokletHttpSession stored = SokletHttpSession.fromServletContext(SokletServletContext.fromDefaults());
		Request request = Request.fromPath(HttpMethod.GET, "/session");
		long creation = stored.getCreationTime();
		Assertions.assertEquals(creation, stored.getLastAccessedTime());
		Assertions.assertSame(stored, stored.getSessionStoreHandle());

		Thread.sleep(20);
		HttpSession first = SokletHttpServletRequest.withRequest(request).httpSession(stored).build().getSession();
		long firstAccess = stored.getLastAccessedTime();
		Assertions.assertTrue(firstAccess > creation);
		Assertions.assertEquals(creation, first.getLastAccessedTime());

		Thread.sleep(20);
		HttpServletRequest secondRequest = SokletHttpServletRequest.withRequest(request).httpSession(first).build();
		long secondAccess = stored.getLastAccessedTime();
		Assertions.assertTrue(secondAccess > firstAccess);
		HttpSession second = secondRequest.getSession();
		Assertions.assertEquals(firstAccess, second.getLastAccessedTime());
		Assertions.assertEquals(creation, first.getLastAccessedTime());
		Assertions.assertSame(stored, ((SokletHttpSession) second).getSessionStoreHandle());
		Assertions.assertSame(second, secondRequest.getSession(false));
		Assertions.assertEquals(secondAccess, stored.getLastAccessedTime());
	}

	@Test
	public void suppliedSessionProvidesTheContextForRequestsAndReplacementSessions() {
		SokletServletContext context = SokletServletContext.fromDefaults();
		context.setSessionTimeout(37);
		context.setAttribute("application", "books");
		SokletHttpSession stored = SokletHttpSession.fromServletContext(context);
		Request request = Request.fromPath(HttpMethod.GET, "/session");
		HttpServletRequest http = SokletHttpServletRequest.withRequest(request).httpSession(stored).build();
		Assertions.assertSame(context, http.getServletContext());
		Assertions.assertEquals("books", http.getServletContext().getAttribute("application"));
		http.getSession().invalidate();
		HttpSession replacement = http.getSession();
		Assertions.assertSame(context, replacement.getServletContext());
		Assertions.assertEquals(37 * 60, replacement.getMaxInactiveInterval());

		SokletServletContext explicit = SokletServletContext.fromDefaults();
		HttpServletRequest overridden = SokletHttpServletRequest.withRequest(request)
				.httpSession(replacement).servletContext(explicit).build();
		Assertions.assertSame(explicit, overridden.getServletContext());
		Assertions.assertNull(overridden.getSession(false));
		replacement.setAttribute("private", "books");
		HttpSession local = overridden.getSession();
		Assertions.assertSame(explicit, local.getServletContext());
		Assertions.assertNull(local.getAttribute("private"));
		Assertions.assertNotEquals(replacement.getId(), local.getId());
		Assertions.assertEquals("books", replacement.getAttribute("private"));

		HttpServletRequest expired = SokletHttpServletRequest.withRequest(request).httpSession(stored).build();
		Assertions.assertNull(expired.getSession(false));
		Assertions.assertNotSame(context, expired.getServletContext());
	}

	@Test
	public void wrappedSessionIsDetachedWhenInvalidated() {
		SokletServletContext context = SokletServletContext.fromDefaults();
		HttpSession stored = SokletHttpSession.fromServletContext(context);
		HttpSession wrapped = (HttpSession) Proxy.newProxyInstance(HttpSession.class.getClassLoader(),
				new Class<?>[]{HttpSession.class}, (proxy, method, args) -> {
					// A container may continue to expose its context after invalidation.
					if (method.getName().equals("getServletContext"))
						return context;
					try {
						return method.invoke(stored, args);
					} catch (InvocationTargetException failure) {
						throw failure.getCause();
					}
				});
		Request request = Request.withPath(HttpMethod.GET, "/session")
				.headers(Map.of("Cookie", List.of("JSESSIONID=" + stored.getId()))).build();
		HttpServletRequest http = SokletHttpServletRequest.withRequest(request).httpSession(wrapped).build();
		Assertions.assertSame(wrapped, http.getSession(false));
		Assertions.assertTrue(http.isRequestedSessionIdValid());
		HttpServletRequest matching = SokletHttpServletRequest.withRequest(request)
				.servletContext(context).httpSession(wrapped).build();
		Assertions.assertSame(wrapped, matching.getSession(false));
		SokletServletContext other = SokletServletContext.fromDefaults();
		HttpServletRequest foreign = SokletHttpServletRequest.withRequest(request)
				.servletContext(other).httpSession(wrapped).build();
		Assertions.assertFalse(foreign.isRequestedSessionIdValid());
		Assertions.assertNull(foreign.getSession(false));
		Assertions.assertSame(other, foreign.getSession().getServletContext());

		http.getSession().invalidate();
		Assertions.assertFalse(http.isRequestedSessionIdValid());
		Assertions.assertNull(http.getSession(false));
		HttpSession replacement = http.getSession();
		replacement.setAttribute("key", "value");
		Assertions.assertSame(replacement, http.getSession(false));
		Assertions.assertSame(context, replacement.getServletContext());
		Assertions.assertNotEquals(stored.getId(), replacement.getId());

		HttpServletRequest expired = SokletHttpServletRequest.withRequest(request).httpSession(wrapped).build();
		Assertions.assertNull(expired.getSession(false));
		Assertions.assertNotSame(context, expired.getServletContext());
	}

	@Test
	public void invalidationWhileReadingTheSuppliedSessionContextLeavesTheRequestUnassociated() {
		SokletServletContext context = SokletServletContext.fromDefaults();
		HttpSession invalidating = (HttpSession) Proxy.newProxyInstance(HttpSession.class.getClassLoader(),
				new Class<?>[]{HttpSession.class}, (proxy, method, args) -> switch (method.getName()) {
					case "getCreationTime" -> 1L;
					case "getServletContext" -> throw new IllegalStateException("Session invalidated");
					default -> throw new AssertionError(method);
				});
		HttpServletRequest request = SokletHttpServletRequest.withRequest(Request.fromPath(HttpMethod.GET, "/session"))
				.servletContext(context).httpSession(invalidating).build();
		Assertions.assertNull(request.getSession(false));
		Assertions.assertSame(context, request.getSession().getServletContext());
	}

	@Test
	public void bindingEventsAcrossRequestsUseTheSameStoreHandleThroughInvalidation() {
		Request request = Request.fromPath(HttpMethod.GET, "/session");
		HttpSession first = SokletHttpServletRequest.withRequest(request).build().getSession();
		SokletHttpSession stored = ((SokletHttpSession) first).getSessionStoreHandle();
		HttpServletRequest secondRequest = SokletHttpServletRequest.withRequest(request).httpSession(stored).build();
		HttpSession second = secondRequest.getSession();
		List<String> notifications = new ArrayList<>();
		HttpSessionBindingListener listener = new HttpSessionBindingListener() {
			@Override
			public void valueBound(HttpSessionBindingEvent event) {
				Assertions.assertSame(stored, event.getSession());
				notifications.add("bound " + event.getName());
			}

			@Override
			public void valueUnbound(HttpSessionBindingEvent event) {
				Assertions.assertSame(stored, event.getSession());
				notifications.add("unbound " + event.getName() + " " + event.getSession().getId());
			}
		};
		first.setAttribute("removed", listener);
		first.setAttribute("invalidated", listener);
		String originalId = stored.getId();
		second.removeAttribute("removed");
		String finalId = secondRequest.changeSessionId();
		second.invalidate();
		Assertions.assertEquals(List.of("bound removed", "bound invalidated", "unbound removed " + originalId,
				"unbound invalidated " + finalId), notifications);
		Assertions.assertEquals(finalId, first.getId());
	}

	@Test
	public void invalidatePreventsAccess() {
		HttpServletRequest http = SokletHttpServletRequest.withRequest(Request.withPath(HttpMethod.GET, "/x").build()).build();
		HttpSession session = http.getSession(true);
		session.setAttribute("foo", "bar");
		session.invalidate();

		Assertions.assertThrows(IllegalStateException.class, () -> session.getAttribute("foo"));
		Assertions.assertThrows(IllegalStateException.class, () -> session.setAttribute("a", 1));
		Assertions.assertThrows(IllegalStateException.class, () -> session.removeAttribute("foo"));
	}

	@Test
	public void getSessionAfterInvalidateCreatesNewSession() {
		HttpServletRequest http = SokletHttpServletRequest.withRequest(Request.withPath(HttpMethod.GET, "/x").build()).build();
		HttpSession session = http.getSession(true);
		String sessionId = session.getId();
		session.invalidate();

		Assertions.assertNull(http.getSession(false));

		HttpSession newSession = http.getSession(true);
		Assertions.assertNotNull(newSession);
		Assertions.assertNotEquals(sessionId, newSession.getId());
		Assertions.assertSame(newSession, http.getSession(false));
	}

	@Test
	public void invalidatePreventsActiveSessionMetadataAccess() {
		HttpServletRequest http = SokletHttpServletRequest.withRequest(Request.withPath(HttpMethod.GET, "/x").build()).build();
		HttpSession session = http.getSession(true);
		session.invalidate();

		Assertions.assertThrows(IllegalStateException.class, session::getCreationTime);
		Assertions.assertThrows(IllegalStateException.class, session::getLastAccessedTime);
		Assertions.assertThrows(IllegalStateException.class, session::getServletContext);
		Assertions.assertThrows(IllegalStateException.class, () -> session.setMaxInactiveInterval(1));
		Assertions.assertThrows(IllegalStateException.class, session::getMaxInactiveInterval);
		Assertions.assertThrows(IllegalStateException.class, session::isNew);
	}

	@Test
	public void invalidateTwiceThrows() {
		HttpServletRequest http = SokletHttpServletRequest.withRequest(Request.withPath(HttpMethod.GET, "/x").build()).build();
		HttpSession session = http.getSession(true);
		session.invalidate();

		Assertions.assertThrows(IllegalStateException.class, session::invalidate);
	}
}
