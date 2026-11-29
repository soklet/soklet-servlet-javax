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
import com.soklet.MarshaledResponse;
import com.soklet.Request;
import com.soklet.EffectiveOriginResolver.TrustPolicy;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.concurrent.ThreadSafe;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import java.util.List;
import java.util.Map;
import java.util.Set;

/*
 * Preferred behavior per RFC 3986: relative redirect is resolved against the parent path.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public class RelativeRedirectResolutionTests {
	@Test
	public void relativeRedirectResolvesAgainstParentPath() throws Exception {
		Request request = Request.withPath(HttpMethod.GET, "/a/b/c")
				.headers(Map.of(
						"Host", List.of("example.com"),
						"X-Forwarded-Proto", List.of("https")
				))
				.build();
		SokletHttpServletResponse resp = responseWithTrustedForwardedHeaders(request);
		resp.sendRedirect("d"); // relative, no leading '/'

		MarshaledResponse mr = resp.toMarshaledResponse();
		// Expected: /a/b/d (parent of /a/b/c is /a/b)
		Assertions.assertEquals(List.of("https://example.com/a/b/d"), mr.getHeaders().get("Location"));
	}

	@Test
	public void relativeRedirectPreservesEmptySegmentsInParentPath() throws Exception {
		for (String base : List.of("/folder//page", "/folder//")) {
			Request request = Request.withRawUrl(HttpMethod.GET, base)
					.headers(Map.of("Host", List.of("example.com"))).build();
			SokletHttpServletResponse response = responseWithTrustedForwardedHeaders(request);
			response.sendRedirect("next?view=1#top");
			Assertions.assertEquals("http://example.com/folder//next?view=1#top", response.getHeader("Location"), base);
		}
	}

	@Test
	public void relativeRedirectNormalizesDotSegments() throws Exception {
		Request request = Request.withPath(HttpMethod.GET, "/a/b/c")
				.headers(Map.of(
						"Host", List.of("example.com"),
						"X-Forwarded-Proto", List.of("https")
				))
				.build();
		SokletHttpServletResponse resp = responseWithTrustedForwardedHeaders(request);
		resp.sendRedirect("../d"); // should normalize /a/b/../d -> /a/d

		MarshaledResponse mr = resp.toMarshaledResponse();
		Assertions.assertEquals(List.of("https://example.com/a/d"), mr.getHeaders().get("Location"));
	}

	@Test
	public void relativeRedirectPreservesQueryAndFragment() throws Exception {
		Request request = Request.withPath(HttpMethod.GET, "/a/b/c")
				.headers(Map.of(
						"Host", List.of("example.com"),
						"X-Forwarded-Proto", List.of("https")
				))
				.build();
		SokletHttpServletResponse resp = responseWithTrustedForwardedHeaders(request);
		resp.sendRedirect("../d?x=../y#frag");

		MarshaledResponse mr = resp.toMarshaledResponse();
		Assertions.assertEquals(List.of("https://example.com/a/d?x=../y#frag"), mr.getHeaders().get("Location"));
	}

	@Test
	public void fragmentOnlyRedirectPreservesBaseQuery() throws Exception {
		Request request = Request.withRawUrl(HttpMethod.GET, "/a/b/c?x=1%2F2&y=a+b")
				.headers(Map.of(
						"Host", List.of("example.com"),
						"X-Forwarded-Proto", List.of("https")
				))
				.build();
		SokletHttpServletResponse resp = responseWithTrustedForwardedHeaders(request);
		resp.sendRedirect("#frag");

		MarshaledResponse mr = resp.toMarshaledResponse();
		Assertions.assertEquals(List.of("https://example.com/a/b/c?x=1%2F2&y=a+b#frag"), mr.getHeaders().get("Location"));
	}

	@Test
	public void relativeRedirectInheritsAnExplicitlyEmptyBaseQuery() throws Exception {
		Request request = Request.withPath(HttpMethod.GET, "/page").headers(Map.of("Host", List.of("example.com"))).build();
		HttpServletRequest base = new HttpServletRequestWrapper(SokletHttpServletRequest.withRequest(request).build()) {
			@Override
			public String getQueryString() {
				return "";
			}
		};
		for (String reference : List.of("", "#section")) {
			SokletHttpServletResponse response = SokletHttpServletResponse.fromHttpServletRequest(base);
			response.sendRedirect(reference);
			Assertions.assertEquals("http://example.com/page?" + reference, response.getHeader("Location"));
		}
	}

	@Test
	public void emptyRedirectPreservesBaseQuery() throws Exception {
		Request request = Request.withRawUrl(HttpMethod.GET, "/a/b/c?x=1%2F2&y=a+b")
				.headers(Map.of(
						"Host", List.of("example.com"),
						"X-Forwarded-Proto", List.of("https")
				))
				.build();
		SokletHttpServletResponse resp = responseWithTrustedForwardedHeaders(request);
		resp.sendRedirect("");

		MarshaledResponse mr = resp.toMarshaledResponse();
		Assertions.assertEquals(List.of("https://example.com/a/b/c?x=1%2F2&y=a+b"), mr.getHeaders().get("Location"));
	}

	private SokletHttpServletResponse responseWithTrustedForwardedHeaders(Request request) {
		HttpServletRequest httpRequest = SokletHttpServletRequest.withRequest(request)
				.forwardedHeaderTrustPolicy(TrustPolicy.TRUST_ALL)
				.build();
		return SokletHttpServletResponse.fromHttpServletRequest(httpRequest);
	}
}
