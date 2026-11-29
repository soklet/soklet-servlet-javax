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
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests for requested session ID extraction.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class RequestedSessionIdTests {
	@Test
	public void urlSessionIdFollowsEmptyOrValuelessMatrixParameters() {
		for (String path : List.of("/path;flag;jsessionid=abc", "/path;;jsessionid=abc",
				"/path;jsessionid;jsessionid=abc", "/path;jsessionid=;jsessionid=abc",
				"/path;flag/next;jsessionid=abc", "/path;other=value;jsessionid=abc")) {
			HttpServletRequest http = SokletHttpServletRequest.fromRequest(Request.withRawUrl(HttpMethod.GET, path).build());
			Assertions.assertEquals("abc", http.getRequestedSessionId(), path);
			Assertions.assertTrue(http.isRequestedSessionIdFromURL(), path);
			Assertions.assertFalse(http.isRequestedSessionIdFromCookie(), path);
		}
	}

	@Test
	public void sessionCookieNameIsCaseSensitive() {
		for (String cookieHeader : new String[]{"jsessionid=wrong; JSESSIONID=right", "JSESSIONID=right; jsessionid=wrong"}) {
			Request request = Request.withRawUrl(HttpMethod.GET, "/path;jsessionid=url")
					.headers(Map.of("Cookie", List.of(cookieHeader))).build();
			HttpServletRequest http = SokletHttpServletRequest.fromRequest(request);
			Assertions.assertEquals("right", http.getRequestedSessionId());
			Assertions.assertTrue(http.isRequestedSessionIdFromCookie());
		}

		HttpServletRequest http = SokletHttpServletRequest.fromRequest(Request.withRawUrl(HttpMethod.GET, "/path;jsessionid=url")
				.headers(Map.of("Cookie", List.of("jsessionid=wrong"))).build());
		Assertions.assertEquals("url", http.getRequestedSessionId());
		Assertions.assertFalse(http.isRequestedSessionIdFromCookie());
		Assertions.assertTrue(http.isRequestedSessionIdFromURL());
	}

	@Test
	public void cookieRequestedSessionIdWinsOverUrl() {
		Request request = Request.withRawUrl(HttpMethod.GET, "/path;jsessionid=url123")
				.headers(Map.of("Cookie", List.of("JSESSIONID=cookie456")))
				.build();

		HttpServletRequest http = SokletHttpServletRequest.withRequest(request).build();

		Assertions.assertEquals("cookie456", http.getRequestedSessionId());
		Assertions.assertTrue(http.isRequestedSessionIdFromCookie());
		Assertions.assertFalse(http.isRequestedSessionIdFromURL());
	}

	@Test
	public void mutatingReturnedCookiePreservesRequestedSessionIdAndSource() {
		SokletHttpSession session = SokletHttpSession.fromServletContext(SokletServletContext.fromDefaults());
		String id = session.getId();
		Request request = Request.withRawUrl(HttpMethod.GET, "/path;jsessionid=fromUrl")
				.headers(Map.of("Cookie", List.of("JSESSIONID=" + id))).build();
		HttpServletRequest http = SokletHttpServletRequest.withRequest(request).httpSession(session).build();

		http.getCookies()[0].setValue("");

		Assertions.assertEquals(id, http.getRequestedSessionId());
		Assertions.assertTrue(http.isRequestedSessionIdValid());
		Assertions.assertTrue(http.isRequestedSessionIdFromCookie());
		Assertions.assertFalse(http.isRequestedSessionIdFromURL());
		Assertions.assertEquals(id, http.getCookies()[0].getValue());
	}

	@Test
	public void urlRequestedSessionIdUsedWhenNoCookiePresent() {
		Request request = Request.withRawUrl(HttpMethod.GET, "/path;jsessionid=url123/next")
				.build();

		HttpServletRequest http = SokletHttpServletRequest.withRequest(request).build();

		Assertions.assertEquals("url123", http.getRequestedSessionId());
		Assertions.assertFalse(http.isRequestedSessionIdFromCookie());
		Assertions.assertTrue(http.isRequestedSessionIdFromURL());
		Assertions.assertTrue(http.isRequestedSessionIdFromUrl());
	}

	@Test
	public void requestedSessionIdAbsentReturnsNull() {
		Request request = Request.withRawUrl(HttpMethod.GET, "/path").build();
		HttpServletRequest http = SokletHttpServletRequest.withRequest(request).build();

		Assertions.assertNull(http.getRequestedSessionId());
		Assertions.assertFalse(http.isRequestedSessionIdFromCookie());
		Assertions.assertFalse(http.isRequestedSessionIdFromURL());
	}
}
