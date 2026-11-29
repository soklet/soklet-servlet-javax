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

import com.soklet.EffectiveOriginResolver;
import com.soklet.EffectiveClientIpResolver;
import com.soklet.EffectiveOriginResolver.TrustPolicy;
import com.soklet.HttpMethod;
import com.soklet.Request;
import com.soklet.Utilities;
import com.soklet.exception.IllegalRequestException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.servlet.AsyncContext;
import javax.servlet.DispatcherType;
import javax.servlet.RequestDispatcher;
import javax.servlet.ServletContext;
import javax.servlet.ServletException;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;
import javax.servlet.http.HttpUpgradeHandler;
import javax.servlet.http.Part;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.security.Principal;
import java.text.ParsePosition;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.SignStyle;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static java.lang.String.format;
import static java.util.Locale.ROOT;
import static java.util.Locale.US;
import static java.util.Locale.getDefault;
import static java.util.Objects.requireNonNull;

/**
 * Soklet integration implementation of {@link HttpServletRequest}.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@NotThreadSafe
public final class SokletHttpServletRequest implements HttpServletRequest {
	@NonNull
	private static final Charset DEFAULT_CHARSET;
	@NonNull
	private static final DateTimeFormatter RFC_1123_PARSER;
	@NonNull
	private static final DateTimeFormatter RFC_850_PARSER;
	@NonNull
	private static final DateTimeFormatter ASCTIME_PARSER;
	@NonNull
	private static final String SESSION_COOKIE_NAME;
	@NonNull
	private static final String SESSION_URL_PARAM;
	private static final int MAX_PARAMETER_PAIRS = 1_000;

	static {
		DEFAULT_CHARSET = StandardCharsets.ISO_8859_1; // Per Servlet spec
		// Fixed English text avoids locale-provider-dependent weekday abbreviations.
		Map<Long, String> shortDays = Map.of(1L, "Mon", 2L, "Tue", 3L, "Wed", 4L, "Thu", 5L, "Fri", 6L, "Sat", 7L, "Sun");
		Map<Long, String> longDays = Map.of(1L, "Monday", 2L, "Tuesday", 3L, "Wednesday", 4L, "Thursday", 5L, "Friday", 6L, "Saturday", 7L, "Sunday");
		Map<Long, String> months = Map.ofEntries(Map.entry(1L, "Jan"), Map.entry(2L, "Feb"), Map.entry(3L, "Mar"),
				Map.entry(4L, "Apr"), Map.entry(5L, "May"), Map.entry(6L, "Jun"), Map.entry(7L, "Jul"), Map.entry(8L, "Aug"),
				Map.entry(9L, "Sep"), Map.entry(10L, "Oct"), Map.entry(11L, "Nov"), Map.entry(12L, "Dec"));
		RFC_1123_PARSER = DateTimeFormatter.RFC_1123_DATE_TIME.withResolverStyle(ResolverStyle.STRICT);
		// RFC 850 uses a full weekday and hyphens. Resolve its rolling century at access time.
		RFC_850_PARSER = new DateTimeFormatterBuilder()
				.parseCaseInsensitive()
				.appendText(ChronoField.DAY_OF_WEEK, longDays)
				.appendPattern(", dd-").appendText(ChronoField.MONTH_OF_YEAR, months).appendLiteral('-')
				.appendValue(ChronoField.YEAR, 2)
				.appendPattern(" HH:mm:ss 'GMT'")
				.toFormatter(US)
				.withZone(ZoneOffset.UTC);

		// asctime: "EEE MMM  d HH:mm:ss yyyy" — allow 1 or 2 spaces before day, no zone in text → default GMT.
		ASCTIME_PARSER = new DateTimeFormatterBuilder()
				.parseCaseInsensitive()
				.appendText(ChronoField.DAY_OF_WEEK, shortDays)
				.appendLiteral(' ').appendText(ChronoField.MONTH_OF_YEAR, months)
				.appendLiteral(' ')
				.optionalStart().appendLiteral(' ').optionalEnd() // tolerate double space before single-digit day
				.appendValue(ChronoField.DAY_OF_MONTH, 1, 2, SignStyle.NOT_NEGATIVE)
				.appendPattern(" HH:mm:ss uuuu")
				.toFormatter(US)
				.withResolverStyle(ResolverStyle.STRICT)
				.withZone(ZoneOffset.UTC);

		SESSION_COOKIE_NAME = "JSESSIONID";
		SESSION_URL_PARAM = "jsessionid";
	}

	@NonNull
	private final Request request;
	@Nullable
	private final String host;
	@Nullable
	private final Integer port;
	@NonNull
	private final ServletContext servletContext;
	@Nullable
	private HttpSession httpSession;
	@NonNull
	private final Map<@NonNull String, @NonNull Object> attributes;
	@NonNull
	private final List<@NonNull Cookie> cookies;
	@Nullable
	private Charset charset;
	@Nullable
	private String unsupportedCharsetName;
	@Nullable
	private String contentType;
	@Nullable
	private Map<@NonNull String, @NonNull List<@NonNull String>> parameters;
	@Nullable
	private IllegalRequestException parameterParsingFailure;
	private boolean parametersAccessed;
	private boolean bodyParametersAccessed;
	@NonNull
	private final TrustPolicy forwardedHeaderTrustPolicy;
	@Nullable
	private final Predicate<@NonNull InetSocketAddress> trustedProxyPredicate;
	@Nullable
	private final Boolean allowOriginFallback;
	@Nullable
	private SokletServletInputStream servletInputStream;
	@Nullable
	private BufferedReader reader;
	@NonNull
	private RequestReadMethod requestReadMethod;

	@NonNull
	public static SokletHttpServletRequest fromRequest(@NonNull Request request) {
		requireNonNull(request);
		return withRequest(request).build();
	}

	@NonNull
	public static Builder withRequest(@NonNull Request request) {
		return new Builder(request);
	}

	private SokletHttpServletRequest(@NonNull Builder builder) {
		requireNonNull(builder);
		requireNonNull(builder.request);

		this.request = builder.request;
		this.attributes = new HashMap<>();
		this.cookies = parseCookies(request);
		this.charset = parseCharacterEncoding(request).orElse(null);
		this.unsupportedCharsetName = this.charset == null ? parseDeclaredCharacterEncodingName(request).orElse(null) : null;
		this.contentType = parseContentType(request).orElse(null);
		this.host = builder.host;
		this.port = builder.port;
		this.forwardedHeaderTrustPolicy = builder.forwardedHeaderTrustPolicy;
		this.trustedProxyPredicate = builder.trustedProxyPredicate;
		this.allowOriginFallback = builder.allowOriginFallback;
		this.requestReadMethod = RequestReadMethod.UNSPECIFIED;
		HttpSession suppliedSession = validSession(builder.httpSession);
		ServletContext context = builder.servletContext;
		if (suppliedSession != null) {
			try {
				ServletContext sessionContext = suppliedSession.getServletContext();
				if (sessionContext == null || (context != null && context != sessionContext))
					suppliedSession = null;
				else
					context = sessionContext;
			} catch (IllegalStateException invalidated) {
				suppliedSession = null;
			}
		}
		this.servletContext = context != null ? context : SokletServletContext.fromDefaults();
		this.httpSession = suppliedSession instanceof SokletHttpSession session
				? session.associateRequest() : suppliedSession;
	}

	@NonNull
	private Request getRequest() {
		return this.request;
	}

	@NonNull
	private Map<@NonNull String, @NonNull Object> getAttributes() {
		return this.attributes;
	}

	@NonNull
	private List<@NonNull Cookie> parseCookies(@NonNull Request request) {
		requireNonNull(request);

		List<@NonNull Cookie> convertedCookies = new ArrayList<>();
		Map<@NonNull String, @NonNull List<@NonNull String>> headers = request.getHeaders();

		for (Entry<@NonNull String, @NonNull List<@NonNull String>> entry : headers.entrySet()) {
			String headerName = entry.getKey();

			if (headerName == null || !"cookie".equalsIgnoreCase(headerName.trim()))
				continue;

			List<@NonNull String> headerValues = entry.getValue();

			if (headerValues == null)
				continue;

			for (String headerValue : headerValues) {
				headerValue = Utilities.trimAggressivelyToNull(headerValue);

				if (headerValue == null)
					continue;

				for (String cookieComponent : splitCookieHeaderRespectingQuotes(headerValue)) {
					cookieComponent = Utilities.trimAggressivelyToNull(cookieComponent);

					if (cookieComponent == null)
						continue;

					String[] cookiePair = cookieComponent.split("=", 2);
					String rawName = Utilities.trimAggressivelyToNull(cookiePair[0]);
					if (cookiePair.length != 2)
						continue;

					String rawValue = Utilities.trimAggressivelyToEmpty(cookiePair[1]);

					if (rawName == null)
						continue;

					String cookieValue = unquoteCookieValueIfNeeded(rawValue);
					try {
						convertedCookies.add(new Cookie(rawName, cookieValue));
					} catch (IllegalArgumentException ignored) {
						// An unrepresentable client cookie must not discard its valid neighbors.
						// In particular, Servlet 4.0 reserves some otherwise valid cookie names.
					}
				}
			}
		}

		return convertedCookies;
	}

	/**
	 * Splits a Cookie header string into components on ';' but ONLY when not inside a quoted value.
	 * Supports backslash-escaped quotes within quoted strings.
	 */
	@NonNull
	private static List<@NonNull String> splitCookieHeaderRespectingQuotes(@NonNull String headerValue) {
		List<@NonNull String> parts = new ArrayList<>();
		StringBuilder current = new StringBuilder(headerValue.length());
		boolean inQuotes = false;
		boolean escape = false;
		boolean seenEquals = false;
		boolean valueStarted = false;

		for (int i = 0; i < headerValue.length(); i++) {
			char c = headerValue.charAt(i);
			if (inQuotes && escape) {
				escape = false;
			} else if (inQuotes && c == '\\') {
				escape = true;
			} else if (c == '"' && inQuotes) {
				if (!isCookieValueTerminator(headerValue, i + 1) && current.indexOf(";") >= 0) {
					// A quote followed by more value text cannot close this quoted
					// value. Recover prior delimiters, then let it open the later
					// cookie's value (for example, bad="oops; session=x; pref="ok").
					String[] recovered = current.toString().split(";", -1);
					for (int part = 0; part < recovered.length - 1; part++)
						parts.add(recovered[part]);
					current.setLength(0);
					current.append(recovered[recovered.length - 1]);
					int equals = current.indexOf("=");
					seenEquals = equals >= 0;
					valueStarted = seenEquals && !current.substring(equals + 1).isBlank();
					inQuotes = seenEquals && !valueStarted;
				} else {
					inQuotes = false;
				}
			} else if (c == '"' && seenEquals && !valueStarted) {
				inQuotes = true;
			} else if (c == ';' && !inQuotes) {
				parts.add(current.toString());
				current.setLength(0);
				seenEquals = false;
				valueStarted = false;
				continue;
			}
			if (seenEquals && !Character.isWhitespace(c))
				valueStarted = true;
			if (c == '=' && !seenEquals)
				seenEquals = true;
			current.append(c);
		}

		// An unterminated quote is malformed; recover later cookies at their delimiters.
		if (inQuotes)
			Collections.addAll(parts, current.toString().split(";", -1));
		else if (current.length() > 0)
			parts.add(current.toString());
		return parts;
	}

	private static boolean isCookieValueTerminator(@NonNull String headerValue, int offset) {
		while (offset < headerValue.length() && Character.isWhitespace(headerValue.charAt(offset)))
			offset++;
		return offset == headerValue.length() || headerValue.charAt(offset) == ';';
	}

	/**
	 * Splits a header value on the given delimiter, ignoring delimiters inside quoted strings.
	 * Supports backslash-escaped quotes within quoted strings.
	 */
	@NonNull
	private static List<@NonNull String> splitHeaderValueRespectingQuotes(@NonNull String headerValue,
																														 char delimiter) {
		List<@NonNull String> parts = new ArrayList<>();
		StringBuilder current = new StringBuilder(headerValue.length());
		boolean inQuotes = false;
		boolean escape = false;

		for (int i = 0; i < headerValue.length(); i++) {
			char c = headerValue.charAt(i);

			if (escape) {
				current.append(c);
				escape = false;
				continue;
			}

			if (c == '\\') {
				escape = true;
				current.append(c);
				continue;
			}

			if (c == '"') {
				inQuotes = !inQuotes;
				current.append(c);
				continue;
			}

			if (c == delimiter && !inQuotes) {
				parts.add(current.toString());
				current.setLength(0);
				continue;
			}

			current.append(c);
		}

		if (current.length() > 0)
			parts.add(current.toString());

		return parts;
	}

	/**
	 * If the cookie value is a quoted-string, remove surrounding quotes and unescape \" \\ and \; .
	 * Otherwise returns the input as-is.
	 */
	@NonNull
	private static String unquoteCookieValueIfNeeded(@NonNull String rawValue) {
		requireNonNull(rawValue);

		if (rawValue.length() >= 2 && rawValue.charAt(0) == '"' && rawValue.charAt(rawValue.length() - 1) == '"') {
			String inner = rawValue.substring(1, rawValue.length() - 1);
			StringBuilder sb = new StringBuilder(inner.length());
			boolean escape = false;

			for (int i = 0; i < inner.length(); i++) {
				char c = inner.charAt(i);

				if (escape) {
					sb.append(c);
					escape = false;
				} else if (c == '\\') {
					escape = true;
				} else {
					sb.append(c);
				}
			}

			if (escape)
				sb.append('\\');

			return sb.toString();
		}

		return rawValue;
	}

	/**
	 * Remove a single pair of surrounding quotes if present.
	 */
	@NonNull
	private static String stripOptionalQuotes(@NonNull String value) {
		requireNonNull(value);

		if (value.length() >= 2) {
			char first = value.charAt(0);
			char last = value.charAt(value.length() - 1);

			if ((first == '"' && last == '"') || (first == '\'' && last == '\''))
				return value.substring(1, value.length() - 1);
		}

		return value;
	}

	@NonNull
	private Optional<Charset> parseCharacterEncoding(@NonNull Request request) {
		requireNonNull(request);
		return Utilities.extractCharsetFromHeaders(request.getHeaders());
	}

	@NonNull
	private Optional<String> parseDeclaredCharacterEncodingName(@NonNull Request request) {
		List<String> values = request.getHeaders().get("Content-Type");
		if (values == null || values.isEmpty())
			return Optional.empty();

		// Charset validation above has already rejected duplicate charset parameters.
		// Retain an unsupported name rather than confusing it with an absent declaration.
		String value = values.getFirst();
		boolean quoted = false;
		boolean escaped = false;
		int start = 0;
		for (int index = 0; index <= value.length(); index++) {
			char ch = index == value.length() ? ';' : value.charAt(index);
			if (index < value.length() && escaped) {
				escaped = false;
			} else if (index < value.length() && quoted && ch == '\\') {
				escaped = true;
			} else if (index < value.length() && ch == '"') {
				quoted = !quoted;
			} else if (index == value.length() || (ch == ';' && !quoted)) {
				if (start > 0) {
					String parameter = value.substring(start, index).trim();
					int equals = parameter.indexOf('=');
					if (equals >= 0 && "charset".equalsIgnoreCase(parameter.substring(0, equals).trim())) {
						String name = parameter.substring(equals + 1).trim();
						name = name.startsWith("'") ? stripOptionalQuotes(name) : unquoteCookieValueIfNeeded(name);
						String retained = Utilities.trimAggressivelyToNull(name);
						return Optional.of(retained == null ? "" : retained);
					}
				}
				start = index + 1;
			}
		}
		return Optional.empty();
	}

	@NonNull
	private Optional<String> parseContentType(@NonNull Request request) {
		requireNonNull(request);
		return Utilities.extractContentTypeFromHeaders(request.getHeaders());
	}

	@NonNull
	private Optional<HttpSession> getHttpSession() {
		this.httpSession = validSession(this.httpSession);
		return Optional.ofNullable(this.httpSession);
	}

	@Nullable
	private static HttpSession validSession(@Nullable HttpSession session) {
		if (session == null)
			return null;
		if (session instanceof SokletHttpSession sokletSession)
			return sokletSession.isInvalidated() ? null : session;

		// The Servlet API requires getCreationTime() to throw after invalidation.
		try {
			session.getCreationTime();
			return session;
		} catch (IllegalStateException invalidated) {
			return null;
		}
	}

	@NonNull
	private Optional<Charset> getCharset() {
		return Optional.ofNullable(this.charset);
	}

	@Nullable
	private Charset getContextRequestCharset() {
		String encoding = getServletContext().getRequestCharacterEncoding();

		if (encoding == null || encoding.isBlank())
			return null;

		try {
			return Charset.forName(encoding);
		} catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
			return null;
		}
	}

	@NonNull
	private Charset getEffectiveCharset() {
		if (this.unsupportedCharsetName != null)
			throw new UnsupportedCharsetException(this.unsupportedCharsetName);
		Charset explicit = this.charset;

		if (explicit != null)
			return explicit;

		Charset context = getContextRequestCharset();
		return context == null ? DEFAULT_CHARSET : context;
	}

	@Nullable
	private Long getContentLengthHeaderValue() {
		String value = getHeader("Content-Length");

		if (value == null)
			return null;

		value = value.trim();

		if (value.isEmpty())
			return null;

		try {
			long parsed = Long.parseLong(value, 10);
			return parsed < 0 ? null : parsed;
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private boolean hasContentLengthHeader() {
		List<@NonNull String> values = getRequest().getHeaders().get("Content-Length");
		return values != null && !values.isEmpty();
	}

	private void setCharset(@Nullable Charset charset) {
		this.charset = charset;
		this.unsupportedCharsetName = null;
	}

	@NonNull
	private Map<@NonNull String, @NonNull List<@NonNull String>> getParameters() {
		this.parametersAccessed = true;

		if (this.parameters != null)
			return this.parameters;

		if (this.parameterParsingFailure != null)
			throw this.parameterParsingFailure;

		try {
			this.parameters = parseParameters();
			return this.parameters;
		} catch (IllegalRequestException e) {
			this.parameterParsingFailure = e;
			throw e;
		}
	}

	@NonNull
	private Map<@NonNull String, @NonNull List<@NonNull String>> parseParameters() {
		Map<@NonNull String, @NonNull List<@NonNull String>> parsed = new LinkedHashMap<>();
		// URL query components use core's UTF-8 contract, independently of body encoding.
		int pairCount = appendParameters(parsed, getRequest().getRawQuery().orElse(""),
				StandardCharsets.UTF_8, StandardCharsets.UTF_8, 0, false);

		// All parameter-family entry points populate the same snapshot, even when a queried
		// name occurs only in the URL. Only eligible POST form bodies are consumed.
		if (getRequest().getHttpMethod() == HttpMethod.POST
				&& getRequestReadMethod() == RequestReadMethod.UNSPECIFIED
				&& this.contentType != null && this.contentType.equalsIgnoreCase("application/x-www-form-urlencoded")) {
			this.bodyParametersAccessed = true;
			Charset charset;
			try {
				charset = getEffectiveCharset();
			} catch (IllegalCharsetNameException | UnsupportedCharsetException failure) {
				throw new IllegalRequestException("Unsupported character encoding in request parameters.");
			}
			setCharset(charset);
			byte[] body = getRequest().getBody().orElse(new byte[0]);
			boolean fullyEncodedComponents = requiresFullyEncodedFormComponents(body, charset);
			appendParameters(parsed, new String(body, StandardCharsets.ISO_8859_1), charset,
					StandardCharsets.ISO_8859_1, pairCount, fullyEncodedComponents);
		}

		parsed.replaceAll((name, values) -> List.copyOf(values));
		return Collections.unmodifiableMap(parsed);
	}

	private static boolean requiresFullyEncodedFormComponents(byte @NonNull [] body, @NonNull Charset charset) {
		String charsetName = charset.name().toUpperCase(Locale.ROOT);
		boolean stateful = charsetName.contains("2022") || charsetName.startsWith("X-WINDOWS-5022");
		if (stateful)
			for (byte value : body)
				if ((value & 0xff) >= 0x80 || value == 0x1b || value == 0x0e || value == 0x0f)
					throw new IllegalRequestException("Stateful form charset requires percent-encoded non-ASCII and shift bytes.");
		// Carrier delimiters are ASCII regardless of the component charset. Other
		// encodings must escape every component byte so encoded text cannot look
		// like a delimiter; ISO-2022 may retain its ordinary raw ASCII text.
		return !stateful && (!charset.canEncode()
				|| !Arrays.equals("&=+%AZaz09".getBytes(StandardCharsets.US_ASCII), "&=+%AZaz09".getBytes(charset)));
	}

	private static int appendParameters(@NonNull Map<@NonNull String, @NonNull List<@NonNull String>> parameters,
			@NonNull String encoded, @NonNull Charset charset, @NonNull Charset rawCharset, int pairCount,
			boolean fullyEncodedComponents) {
		requireNonNull(parameters);
		requireNonNull(encoded);
		requireNonNull(charset);
		requireNonNull(rawCharset);

		// Scan one pair at a time: splitting the entire body first can allocate
		// millions of strings before enforcing the same 1,000-pair limit as core.
		for (int start = 0; start < encoded.length();) {
			int end = encoded.indexOf('&', start);
			if (end == -1)
				end = encoded.length();
			if (end == start) {
				start = end + 1;
				continue;
			}
			if (++pairCount > MAX_PARAMETER_PAIRS)
				throw new IllegalRequestException("Too many request parameters.");
			String pair = encoded.substring(start, end);
			start = end + 1;

			int separator = pair.indexOf('=');
			String rawName = separator < 0 ? pair : pair.substring(0, separator);
			String rawValue = separator < 0 ? "" : pair.substring(separator + 1);

			try {
				String name = decodeParameter(rawName, charset, rawCharset, fullyEncodedComponents);
				String value = decodeParameter(rawValue, charset, rawCharset, fullyEncodedComponents);
				parameters.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
			} catch (IllegalArgumentException e) {
				throw new IllegalRequestException("Invalid encoding in request parameter");
			}
		}
		return pairCount;
	}

	@NonNull
	private static String decodeParameter(@NonNull String encoded, @NonNull Charset charset, @NonNull Charset rawCharset,
			boolean fullyEncoded) {
		requireNonNull(encoded);
		requireNonNull(charset);
		requireNonNull(rawCharset);

		// The form's ISO-8859-1 carrier preserves every original byte; raw query
		// characters are UTF-8. Decode literal and escaped bytes together so malformed
		// input fails without confusing it with a legitimately encoded U+FFFD.
		byte[] bytes = encoded.getBytes(rawCharset);
		int decodedLength = 0;
		for (int index = 0; index < bytes.length; index++) {
			int value = bytes[index] & 0xFF;
			if (value == '%') {
				if (index + 2 >= bytes.length)
					throw new IllegalArgumentException("Invalid percent escape");
				int high = "0123456789abcdef".indexOf(Character.toLowerCase((char) (bytes[index + 1] & 0xFF)));
				int low = "0123456789abcdef".indexOf(Character.toLowerCase((char) (bytes[index + 2] & 0xFF)));
				if (high < 0 || low < 0)
					throw new IllegalArgumentException("Invalid percent escape");
				value = high * 16 + low;
				index += 2;
			} else {
				if (fullyEncoded)
					throw new IllegalArgumentException("Non-ASCII-compatible form charset requires percent-encoded component bytes.");
				if (value == '+')
					value = ' ';
			}
			bytes[decodedLength++] = (byte) value;
		}

		try {
			return charset.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes, 0, decodedLength)).toString();
		} catch (CharacterCodingException e) {
			throw new IllegalArgumentException("Invalid charset bytes in request parameter", e);
		}
	}

	private boolean shouldTrustForwardedHeaders() {
		if (this.forwardedHeaderTrustPolicy == TrustPolicy.TRUST_ALL)
			return true;

		if (this.forwardedHeaderTrustPolicy == TrustPolicy.TRUST_NONE)
			return false;

		if (this.trustedProxyPredicate == null)
			return false;

		InetSocketAddress remoteAddress = getRequest().getRemoteAddress().orElse(null);
		return remoteAddress != null && this.trustedProxyPredicate.test(remoteAddress);
	}

	@NonNull
	private EffectiveClientIpResolver effectiveClientIpResolver() {
		EffectiveClientIpResolver resolver = EffectiveClientIpResolver.withRequest(getRequest(), this.forwardedHeaderTrustPolicy);
		if (this.trustedProxyPredicate != null)
			resolver.trustedProxyPredicate(this.trustedProxyPredicate);
		return resolver;
	}

	@Nullable
	private ForwardedClient extractForwardedClientFromHeaders() {
		return selectForwardedClient("Forwarded");
	}

	@Nullable
	private ForwardedClient selectForwardedClient(@NonNull String headerName) {
		InetAddress effectiveAddress = effectiveClientIpResolver().resolve().orElse(null);
		List<String> values = getRequest().getHeaders().get(headerName);
		if (effectiveAddress == null || values == null)
			return null;

		List<String> entries = new ArrayList<>();
		for (String value : values)
			entries.addAll(splitHeaderValueRespectingQuotes(value, ','));
		if (this.forwardedHeaderTrustPolicy == TrustPolicy.TRUST_PROXY_ALLOWLIST)
			Collections.reverse(entries);

		for (String entry : entries) {
			InetAddress candidateAddress = EffectiveClientIpResolver.withHeaders(Map.of(headerName, List.of(entry)), TrustPolicy.TRUST_ALL)
					.resolve().orElse(null);
			if (!effectiveAddress.equals(candidateAddress))
				continue;
			return headerName.equals("Forwarded") ? extractForwardedClientFromHeaderValue(entry)
					: parseForwardedForValue(stripOptionalQuotes(entry.trim()));
		}
		return null;
	}

	@Nullable
	private ForwardedClient extractForwardedClientFromHeaderValue(@Nullable String headerValue) {
		headerValue = Utilities.trimAggressivelyToNull(headerValue);

		if (headerValue == null)
			return null;

		for (String forwardedEntry : splitHeaderValueRespectingQuotes(headerValue, ',')) {
			forwardedEntry = Utilities.trimAggressivelyToNull(forwardedEntry);

			if (forwardedEntry == null)
				continue;

			for (String component : splitHeaderValueRespectingQuotes(forwardedEntry, ';')) {
				component = Utilities.trimAggressivelyToNull(component);

				if (component == null)
					continue;

				String[] nameValue = component.split("=", 2);

				if (nameValue.length != 2)
					continue;

				String name = Utilities.trimAggressivelyToNull(nameValue[0]);

				if (name == null || !"for".equalsIgnoreCase(name))
					continue;

				String value = Utilities.trimAggressivelyToNull(nameValue[1]);

				if (value == null)
					continue;

				value = stripOptionalQuotes(value);
				value = Utilities.trimAggressivelyToNull(value);

				if (value == null)
					continue;

				ForwardedClient normalized = parseForwardedForValue(value);

				if (normalized != null)
					return normalized;
			}
		}

		return null;
	}

	@Nullable
	private ForwardedClient parseForwardedForValue(@NonNull String value) {
		requireNonNull(value);

		String normalized = value.trim();

		if (normalized.isEmpty())
			return null;

		if ("unknown".equalsIgnoreCase(normalized) || normalized.startsWith("_"))
			return null;

		if (normalized.startsWith("[")) {
			int close = normalized.indexOf(']');

			if (close > 0) {
				String host = normalized.substring(1, close);

				if (host.isEmpty())
					return null;

				Integer port = null;
				String rest = normalized.substring(close + 1).trim();

				if (!rest.isEmpty()) {
					if (!rest.startsWith(":"))
						return null;

					String portToken = Utilities.trimAggressivelyToNull(rest.substring(1));

					if (portToken != null) {
						try {
							port = Integer.parseInt(portToken, 10);
						} catch (Exception ignored) {
							// Ignore invalid port.
						}
					}
				}

				return new ForwardedClient(host, port);
			}

			return null;
		}

		int colonCount = 0;

		for (int i = 0; i < normalized.length(); i++) {
			if (normalized.charAt(i) == ':')
				colonCount++;
		}

		if (colonCount == 0)
			return new ForwardedClient(normalized, null);

		if (colonCount == 1) {
			int colon = normalized.indexOf(':');
			String host = normalized.substring(0, colon).trim();

			if (host.isEmpty())
				return null;

			String portToken = Utilities.trimAggressivelyToNull(normalized.substring(colon + 1));
			Integer port = null;

			if (portToken != null) {
				try {
					port = Integer.parseInt(portToken, 10);
				} catch (Exception ignored) {
					// Ignore invalid port.
				}
			}

			return new ForwardedClient(host, port);
		}

		return new ForwardedClient(normalized, null);
	}

	@Nullable
	private ForwardedClient extractXForwardedClientFromHeaders() {
		return selectForwardedClient("X-Forwarded-For");
	}

	private static final class ForwardedClient {
		@NonNull
		private final String host;
		@Nullable
		private final Integer port;

		private ForwardedClient(@NonNull String host,
														@Nullable Integer port) {
			this.host = requireNonNull(host);
			this.port = port;
		}

		@NonNull
		private String getHost() {
			return this.host;
		}

		@Nullable
		private Integer getPort() {
			return this.port;
		}
	}

	@NonNull
	private Optional<String> getHost() {
		return Optional.ofNullable(this.host);
	}

	@NonNull
	private Optional<Integer> getPort() {
		return Optional.ofNullable(this.port);
	}

	@NonNull
	private Optional<String> getEffectiveOrigin() {
		EffectiveOriginResolver resolver = EffectiveOriginResolver.withRequest(
				getRequest(),
				this.forwardedHeaderTrustPolicy
		);

		if (this.trustedProxyPredicate != null)
			resolver.trustedProxyPredicate(this.trustedProxyPredicate);

		if (this.allowOriginFallback != null)
			resolver.allowOriginFallback(this.allowOriginFallback);

		return resolver.resolve();
	}

	@NonNull
	private Optional<URI> getEffectiveOriginUri() {
		String effectiveOrigin = getEffectiveOrigin().orElse(null);

		if (effectiveOrigin == null)
			return Optional.empty();

		try {
			return Optional.of(URI.create(effectiveOrigin));
		} catch (Exception ignored) {
			return Optional.empty();
		}
	}

	private int defaultPortForScheme(@Nullable String scheme) {
		if (scheme == null)
			return 0;

		if ("https".equalsIgnoreCase(scheme))
			return 443;

		if ("http".equalsIgnoreCase(scheme))
			return 80;

		return 0;
	}

	@NonNull
	private String stripIpv6Brackets(@NonNull String host) {
		requireNonNull(host);

		if (host.startsWith("[") && host.endsWith("]") && host.length() > 2)
			return host.substring(1, host.length() - 1);

		return host;
	}

	private boolean isIpv4Literal(@NonNull String value) {
		requireNonNull(value);
		String[] parts = value.split("\\.", -1);

		if (parts.length != 4)
			return false;

		for (String part : parts) {
			if (part.isEmpty())
				return false;

			int acc = 0;

			for (int i = 0; i < part.length(); i++) {
				char c = part.charAt(i);
				if (c < '0' || c > '9')
					return false;
				acc = acc * 10 + (c - '0');
				if (acc > 255)
					return false;
			}
		}

		return true;
	}

	private boolean isIpv6Literal(@NonNull String value) {
		requireNonNull(value);
		return value.indexOf(':') >= 0;
	}

	@Nullable
	private String hostFromAuthority(@Nullable String authority) {
		if (authority == null)
			return null;

		String normalized = authority.trim();

		if (normalized.isEmpty())
			return null;

		int at = normalized.lastIndexOf('@');

		if (at >= 0)
			normalized = normalized.substring(at + 1);

		if (normalized.startsWith("[")) {
			int close = normalized.indexOf(']');

			if (close > 0)
				return normalized.substring(1, close);

			return null;
		}

		int colon = normalized.indexOf(':');
		return colon > 0 ? normalized.substring(0, colon) : normalized;
	}

	@Nullable
	private Integer portFromAuthority(@Nullable String authority) {
		if (authority == null)
			return null;

		String normalized = authority.trim();

		if (normalized.isEmpty())
			return null;

		int at = normalized.lastIndexOf('@');

		if (at >= 0)
			normalized = normalized.substring(at + 1);

		if (normalized.startsWith("[")) {
			int close = normalized.indexOf(']');

			if (close > 0 && normalized.length() > close + 1 && normalized.charAt(close + 1) == ':') {
				String portString = normalized.substring(close + 2).trim();

				try {
					return Integer.parseInt(portString, 10);
				} catch (Exception ignored) {
					return null;
				}
			}

			return null;
		}

		int colon = normalized.indexOf(':');

		if (colon > 0 && normalized.indexOf(':', colon + 1) == -1) {
			String portString = normalized.substring(colon + 1).trim();

			try {
				return Integer.parseInt(portString, 10);
			} catch (Exception ignored) {
				return null;
			}
		}

		return null;
	}

	@NonNull
	private Optional<SokletServletInputStream> getServletInputStream() {
		return Optional.ofNullable(this.servletInputStream);
	}

	private void setServletInputStream(@Nullable SokletServletInputStream servletInputStream) {
		this.servletInputStream = servletInputStream;
	}

	@NonNull
	private Optional<BufferedReader> getBufferedReader() {
		return Optional.ofNullable(this.reader);
	}

	private void setBufferedReader(@Nullable BufferedReader reader) {
		this.reader = reader;
	}

	@NonNull
	private RequestReadMethod getRequestReadMethod() {
		return this.requestReadMethod;
	}

	private void setRequestReadMethod(@NonNull RequestReadMethod requestReadMethod) {
		requireNonNull(requestReadMethod);
		this.requestReadMethod = requestReadMethod;
	}

	private enum RequestReadMethod {
		UNSPECIFIED,
		INPUT_STREAM,
		READER
	}

	/**
	 * Builder used to construct instances of {@link SokletHttpServletRequest}.
	 * <p>
	 * This class is intended for use by a single thread.
	 *
	 * @author <a href="https://www.revetkn.com">Mark Allen</a>
	 */
	@NotThreadSafe
	public static final class Builder {
		@NonNull
		private Request request;
		@Nullable
		private Integer port;
		@Nullable
		private String host;
		@Nullable
		private ServletContext servletContext;
		@Nullable
		private HttpSession httpSession;
		@NonNull
		private TrustPolicy forwardedHeaderTrustPolicy;
		@Nullable
		private Predicate<@NonNull InetSocketAddress> trustedProxyPredicate;
		@Nullable
		private Boolean allowOriginFallback;

		@NonNull
		private Builder(@NonNull Request request) {
			requireNonNull(request);
			this.request = request;
			this.forwardedHeaderTrustPolicy = TrustPolicy.TRUST_NONE;
		}

		@NonNull
		public Builder request(@NonNull Request request) {
			requireNonNull(request);
			this.request = request;
			return this;
		}

		@NonNull
		public Builder host(@Nullable String host) {
			this.host = host;
			return this;
		}

		@NonNull
		public Builder port(@Nullable Integer port) {
			this.port = port;
			return this;
		}

		@NonNull
		public Builder servletContext(@Nullable ServletContext servletContext) {
			this.servletContext = servletContext;
			return this;
		}

		/**
		 * Supplies a session for this request. A valid session provides the request's servlet
		 * context when none is configured. With an explicit context, only sessions owned by
		 * that context instance can be associated with the request.
		 *
		 * @param httpSession session to associate, or {@code null} for a request without an existing session
		 * @return this builder
		 */
		@NonNull
		public Builder httpSession(@Nullable HttpSession httpSession) {
			this.httpSession = httpSession;
			return this;
		}

		@NonNull
		public Builder forwardedHeaderTrustPolicy(@NonNull TrustPolicy forwardedHeaderTrustPolicy) {
			requireNonNull(forwardedHeaderTrustPolicy);
			this.forwardedHeaderTrustPolicy = forwardedHeaderTrustPolicy;
			return this;
		}

		@NonNull
		public Builder trustedProxyPredicate(@Nullable Predicate<@NonNull InetSocketAddress> trustedProxyPredicate) {
			this.trustedProxyPredicate = trustedProxyPredicate;
			return this;
		}

		@NonNull
		public Builder trustedProxyAddresses(@NonNull Set<@NonNull InetAddress> trustedProxyAddresses) {
			requireNonNull(trustedProxyAddresses);
			Set<@NonNull InetAddress> normalizedAddresses = Set.copyOf(trustedProxyAddresses);
			this.trustedProxyPredicate = remoteAddress -> {
				if (remoteAddress == null)
					return false;

				InetAddress address = remoteAddress.getAddress();
				return address != null && normalizedAddresses.contains(address);
			};
			return this;
		}

		@NonNull
		public Builder allowOriginFallback(@Nullable Boolean allowOriginFallback) {
			this.allowOriginFallback = allowOriginFallback;
			return this;
		}

		@NonNull
		public SokletHttpServletRequest build() {
			if (this.forwardedHeaderTrustPolicy == TrustPolicy.TRUST_PROXY_ALLOWLIST
					&& this.trustedProxyPredicate == null) {
				throw new IllegalStateException(format("%s policy requires a trusted proxy predicate or allowlist.",
						TrustPolicy.TRUST_PROXY_ALLOWLIST));
			}

			return new SokletHttpServletRequest(this);
		}
	}

	// Implementation of HttpServletRequest methods below:

	// Helpful reference at https://stackoverflow.com/a/21046620 by Victor Stafusa - BozoNaCadeia
	//
	// Method              URL-Decoded Result
	// ----------------------------------------------------
	// getContextPath()        no      /app
	// getLocalAddr()                  127.0.0.1
	// getLocalName()                  30thh.loc
	// getLocalPort()                  8480
	// getMethod()                     GET
	// getPathInfo()           yes     /a?+b
	// getProtocol()                   HTTP/1.1
	// getQueryString()        no      p+1=c+d&p+2=e+f
	// getRequestedSessionId() no      S%3F+ID
	// getRequestURI()         no      /app/test%3F/a%3F+b;jsessionid=S+ID
	// getRequestURL()         no      http://30thh.loc:8480/app/test%3F/a%3F+b;jsessionid=S+ID
	// getScheme()                     http
	// getServerName()                 30thh.loc
	// getServerPort()                 8480
	// getServletPath()        yes     /test?
	// getParameterNames()     yes     [p 2, p 1]
	// getParameter("p 1")     yes     c d

	@Override
	@Nullable
	public String getAuthType() {
		// This is legal according to spec
		return null;
	}

	@Override
	public @NonNull Cookie @Nullable [] getCookies() {
		if (this.cookies.isEmpty())
			return null;

		Cookie[] copies = new Cookie[this.cookies.size()];
		for (int i = 0; i < copies.length; i++)
			copies[i] = (Cookie) this.cookies.get(i).clone();
		return copies;
	}

	@Override
	public long getDateHeader(@Nullable String name) {
		if (name == null)
			return -1;

		String value = getHeader(name);

		if (value == null)
			return -1;

		// Try the HTTP-date formats, including the obsolete RFC 850 and asctime forms.
		for (DateTimeFormatter fmt : List.of(RFC_1123_PARSER, ASCTIME_PARSER)) {
			try {
				return Instant.from(fmt.parse(value)).toEpochMilli();
			} catch (Exception ignored) {
				// try next
			}
		}

		try {
			return parseRfc850Date(value, Instant.now()).toEpochMilli();
		} catch (DateTimeException ignored) {
			// Keep the existing epoch-millis fallback.
		}

		// Fallback: epoch millis
		try {
			return Long.parseLong(value);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(
					String.format("Header with name '%s' and value '%s' cannot be converted to a date", name, value),
					e
			);
		}
	}

	@NonNull
	static Instant parseRfc850Date(@NonNull String value, @NonNull Instant now) {
		requireNonNull(value);
		requireNonNull(now);

		ParsePosition position = new ParsePosition(0);
		TemporalAccessor fields = RFC_850_PARSER.parseUnresolved(value, position);

		if (fields == null || position.getErrorIndex() >= 0 || position.getIndex() != value.length())
			throw new DateTimeException("Invalid RFC 850 date");

		// Resolve the weekday only after choosing the century: 1994 and 2094 have
		// different weekdays. A leap-year baseline also keeps February 29 intact.
		LocalDateTime parsed = LocalDateTime.of(2000 + fields.get(ChronoField.YEAR),
				fields.get(ChronoField.MONTH_OF_YEAR), fields.get(ChronoField.DAY_OF_MONTH),
				fields.get(ChronoField.HOUR_OF_DAY), fields.get(ChronoField.MINUTE_OF_HOUR),
				fields.get(ChronoField.SECOND_OF_MINUTE));
		LocalDateTime latest = LocalDateTime.ofInstant(now, ZoneOffset.UTC).plusYears(50);
		int year = (latest.getYear() / 100) * 100 + fields.get(ChronoField.YEAR);

		// Compare the full timestamp, not just its year. Exactly 50 years ahead
		// is allowed; anything later belongs to the previous century (RFC 9110).
		if (year > latest.getYear() || (year == latest.getYear()
				&& parsed.withYear(2000).isAfter(latest.withYear(2000))))
			year -= 100;

		LocalDateTime resolved = LocalDateTime.of(year, parsed.getMonth(), parsed.getDayOfMonth(),
				parsed.getHour(), parsed.getMinute(), parsed.getSecond());

		if (resolved.getDayOfWeek().getValue() != fields.get(ChronoField.DAY_OF_WEEK))
			throw new DateTimeException("RFC 850 weekday does not match its date");

		return resolved.toInstant(ZoneOffset.UTC);
	}

	@Override
	@Nullable
	public String getHeader(@Nullable String name) {
		if (name == null)
			return null;

		List<@NonNull String> values = getRequest().getHeaders().get(name);

		if (values == null || values.isEmpty())
			return null;

		return values.iterator().next();
	}

	@Override
	@NonNull
	public Enumeration<@NonNull String> getHeaders(@Nullable String name) {
		if (name == null)
			return Collections.emptyEnumeration();

		List<@NonNull String> values = request.getHeaders().get(name);
		return values == null ? Collections.emptyEnumeration() : Collections.enumeration(values);
	}

	@Override
	@NonNull
	public Enumeration<@NonNull String> getHeaderNames() {
		return Collections.enumeration(getRequest().getHeaders().keySet());
	}

	@Override
	public int getIntHeader(@Nullable String name) {
		if (name == null)
			return -1;

		String value = getHeader(name);

		if (value == null)
			return -1;

		// Throws NumberFormatException if parsing fails, per spec
		return Integer.valueOf(value, 10);
	}

	@Override
	@NonNull
	public String getMethod() {
		return getRequest().getHttpMethod().name();
	}

	@Override
	@Nullable
	public String getPathInfo() {
		return getRequest().getPath();
	}

	@Override
	@Nullable
	public String getPathTranslated() {
		return null;
	}

	@Override
	@NonNull
	public String getContextPath() {
		return "";
	}

	@Override
	@Nullable
	public String getQueryString() {
		return getRequest().getRawQuery().orElse(null);
	}

	@Override
	@Nullable
	public String getRemoteUser() {
		// This is legal according to spec
		return null;
	}

	@Override
	public boolean isUserInRole(@Nullable String role) {
		// This is legal according to spec
		return false;
	}

	@Override
	@Nullable
	public Principal getUserPrincipal() {
		// This is legal according to spec
		return null;
	}

	@Nullable
	private String extractRequestedSessionIdFromCookie() {
		for (Cookie cookie : this.cookies) {
			String name = cookie.getName();

			if (SESSION_COOKIE_NAME.equals(name)) {
				String value = cookie.getValue();

				if (value != null && !value.isEmpty())
					return value;
			}
		}

		return null;
	}

	@Nullable
	private String extractRequestedSessionIdFromUrl() {
		String rawPath = getRequest().getRawPath();
		int length = rawPath.length();
		int index = 0;

		while (index < length) {
			int semicolon = rawPath.indexOf(';', index);

			if (semicolon < 0)
				break;

			int nameStart = semicolon + 1;

			if (nameStart >= length)
				break;

			int nameEnd = nameStart;

			while (nameEnd < length) {
				char ch = rawPath.charAt(nameEnd);

				if (ch == '=' || ch == ';' || ch == '/')
					break;

				nameEnd++;
			}

			// Keep a terminating semicolon available to begin the next parameter.
			if (nameEnd == nameStart) {
				index = nameEnd;
				continue;
			}

			String name = rawPath.substring(nameStart, nameEnd);

			if (!SESSION_URL_PARAM.equalsIgnoreCase(name)) {
				index = nameEnd;
				continue;
			}

			if (nameEnd >= length || rawPath.charAt(nameEnd) != '=') {
				index = nameEnd;
				continue;
			}

			int valueStart = nameEnd + 1;
			int valueEnd = valueStart;

			while (valueEnd < length) {
				char ch = rawPath.charAt(valueEnd);

				if (ch == ';' || ch == '/')
					break;

				valueEnd++;
			}

			if (valueEnd == valueStart) {
				index = valueEnd;
				continue;
			}

			String value = rawPath.substring(valueStart, valueEnd);

			if (!value.isEmpty())
				return value;

			index = valueEnd;
		}

		return null;
	}

	@Override
	@Nullable
	public String getRequestedSessionId() {
		String cookieSessionId = extractRequestedSessionIdFromCookie();

		if (cookieSessionId != null)
			return cookieSessionId;

		return extractRequestedSessionIdFromUrl();
	}

	@Override
	@NonNull
	public String getRequestURI() {
		return getRequest().getRawPath();
	}

	@Override
	@NonNull
	public StringBuffer getRequestURL() {
		String rawPath = getRequest().getRawPath();

		if ("*".equals(rawPath))
			return new StringBuffer(rawPath);

		// Try forwarded/synthesized absolute prefix first
		String effectiveOrigin = getEffectiveOrigin().orElse(null);

		if (effectiveOrigin != null)
			return new StringBuffer(format("%s%s", effectiveOrigin, rawPath));

		// Fall back to builder-provided host/port when available
		String scheme = getScheme(); // Soklet returns "http" by design
		String host = getServerName();
		int port = getServerPort();
		boolean defaultPort = port <= 0 || ("https".equalsIgnoreCase(scheme) && port == 443) || ("http".equalsIgnoreCase(scheme) && port == 80);
		String authorityHost = host;

		if (host != null && host.indexOf(':') >= 0 && !host.startsWith("[") && !host.endsWith("]"))
			authorityHost = "[" + host + "]";

		String authority = defaultPort ? authorityHost : authorityHost + ":" + port;
		return new StringBuffer(format("%s://%s%s", scheme, authority, rawPath));
	}

	@Override
	@NonNull
	public String getServletPath() {
		// This is legal according to spec
		return "";
	}

	@Override
	@Nullable
	public HttpSession getSession(boolean create) {
		HttpSession session = getHttpSession().orElse(null);
		if (create && session == null) {
			session = SokletHttpSession.createForRequest(getServletContext());
			this.httpSession = session;
		}
		return session;
	}

	@Override
	@NonNull
	public HttpSession getSession() {
		return requireNonNull(getSession(true));
	}

	@Override
	@NonNull
	public String changeSessionId() {
		HttpSession currentHttpSession = getHttpSession().orElse(null);

		if (currentHttpSession == null)
			throw new IllegalStateException("No session is present");

		if (!(currentHttpSession instanceof SokletHttpSession))
			throw new IllegalStateException(format("Cannot change session IDs. Session must be of type %s; instead it is of type %s",
					SokletHttpSession.class.getSimpleName(), currentHttpSession.getClass().getSimpleName()));

		UUID newSessionId = UUID.randomUUID();
		((SokletHttpSession) currentHttpSession).setSessionId(newSessionId);
		return String.valueOf(newSessionId);
	}

	@Override
	public boolean isRequestedSessionIdValid() {
		String requestedSessionId = getRequestedSessionId();

		if (requestedSessionId == null)
			return false;

		HttpSession currentSession = getHttpSession().orElse(null);

		if (currentSession == null)
			return false;

		return requestedSessionId.equals(currentSession.getId());
	}

	@Override
	public boolean isRequestedSessionIdFromCookie() {
		return extractRequestedSessionIdFromCookie() != null;
	}

	@Override
	public boolean isRequestedSessionIdFromURL() {
		if (extractRequestedSessionIdFromCookie() != null)
			return false;

		return extractRequestedSessionIdFromUrl() != null;
	}

	@Override
	@Deprecated
	public boolean isRequestedSessionIdFromUrl() {
		return isRequestedSessionIdFromURL();
	}

	@Override
	public boolean authenticate(@NonNull HttpServletResponse httpServletResponse) throws IOException, ServletException {
		requireNonNull(httpServletResponse);
		// TODO: perhaps revisit this in the future
		throw new ServletException("Authentication is not supported");
	}

	@Override
	public void login(@Nullable String username,
										@Nullable String password) throws ServletException {
		// This is legal according to spec
		throw new ServletException("Authentication login is not supported");
	}

	@Override
	public void logout() throws ServletException {
		// This is legal according to spec
		throw new ServletException("Authentication logout is not supported");
	}

	@Override
	@NonNull
	public Collection<@NonNull Part> getParts() throws IOException, ServletException {
		// Legal if the request body is larger than maxRequestSize, or any Part in the request is larger than maxFileSize,
		// or there is no @MultipartConfig or multipart-config in deployment descriptors
		throw new ServletException("Servlet multipart configuration is not supported");
	}

	@Override
	@Nullable
	public Part getPart(@Nullable String name) throws IOException, ServletException {
		// Legal if the request body is larger than maxRequestSize, or any Part in the request is larger than maxFileSize,
		// or there is no @MultipartConfig or multipart-config in deployment descriptors
		throw new ServletException("Servlet multipart configuration is not supported");
	}

	@Override
	@NonNull
	public <T extends HttpUpgradeHandler> T upgrade(@Nullable Class<T> handlerClass) throws IOException, ServletException {
		// Legal if the given handlerClass fails to be instantiated
		throw new ServletException("HTTP upgrade is not supported");
	}

	@Override
	@Nullable
	public Object getAttribute(@Nullable String name) {
		if (name == null)
			return null;

		return getAttributes().get(name);
	}

	@Override
	@NonNull
	public Enumeration<@NonNull String> getAttributeNames() {
		return Collections.enumeration(new ArrayList<>(getAttributes().keySet()));
	}

	@Override
	@Nullable
	public String getCharacterEncoding() {
		if (this.unsupportedCharsetName != null)
			return this.unsupportedCharsetName;
		Charset explicit = getCharset().orElse(null);

		if (explicit != null)
			return explicit.name();

		Charset context = getContextRequestCharset();
		return context == null ? null : context.name();
	}

	@Override
	public void setCharacterEncoding(@Nullable String env) throws UnsupportedEncodingException {
		// Note that spec says: "This method must be called prior to reading request parameters or
		// reading input using getReader(). Otherwise, it has no effect."
		if (this.parametersAccessed || getRequestReadMethod() == RequestReadMethod.READER)
			return;

		if (env == null) {
			setCharset(null);
		} else {
			try {
				setCharset(Charset.forName(env));
			} catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
				throw new UnsupportedEncodingException(format("Not sure how to handle character encoding '%s'", env));
			}
		}

		this.parameters = null;
	}

	@Override
	public int getContentLength() {
		Long length = getContentLengthHeaderValue();

		if (length != null) {
			if (length > Integer.MAX_VALUE)
				return -1;

			return length.intValue();
		}

		if (hasContentLengthHeader())
			return -1;

		byte[] body = getRequest().getBody().orElse(null);

		if (body == null || body.length > Integer.MAX_VALUE)
			return -1;

		return body.length;
	}

	@Override
	public long getContentLengthLong() {
		Long length = getContentLengthHeaderValue();

		if (length != null)
			return length;

		if (hasContentLengthHeader())
			return -1;

		byte[] body = getRequest().getBody().orElse(null);
		return body == null ? -1 : body.length;
	}

	@Override
	@Nullable
	public String getContentType() {
		String headerValue = getHeader("Content-Type");
		return headerValue != null ? headerValue : this.contentType;
	}

	@Override
	@NonNull
	public ServletInputStream getInputStream() throws IOException {
		RequestReadMethod currentReadMethod = getRequestReadMethod();

		if (currentReadMethod == RequestReadMethod.UNSPECIFIED) {
			setRequestReadMethod(RequestReadMethod.INPUT_STREAM);
			byte[] body = this.bodyParametersAccessed ? new byte[]{} : getRequest().getBody().orElse(new byte[]{});
			setServletInputStream(SokletServletInputStream.fromInputStream(new ByteArrayInputStream(body)));
			return getServletInputStream().get();
		} else if (currentReadMethod == RequestReadMethod.INPUT_STREAM) {
			return getServletInputStream().get();
		} else {
			throw new IllegalStateException("getReader() has already been called for this request");
		}
	}

	@Override
	@Nullable
	public String getParameter(@Nullable String name) {
		if (name == null)
			return null;

		List<@NonNull String> values = getParameters().get(name);
		return values == null || values.isEmpty() ? null : values.get(0);
	}

	@Override
	@NonNull
	public Enumeration<@NonNull String> getParameterNames() {
		return Collections.enumeration(getParameters().keySet());
	}

	@Override
	public @NonNull String @Nullable [] getParameterValues(@Nullable String name) {
		if (name == null)
			return null;

		List<@NonNull String> values = getParameters().get(name);
		return values == null ? null : values.toArray(new String[0]);
	}

	@Override
	@NonNull
	public Map<@NonNull String, @NonNull String @NonNull []> getParameterMap() {
		Map<@NonNull String, @NonNull String @NonNull []> finalParameterMap = new LinkedHashMap<>();

		for (Entry<@NonNull String, @NonNull List<@NonNull String>> entry : getParameters().entrySet())
			finalParameterMap.put(entry.getKey(), entry.getValue().toArray(new String[0]));

		return Collections.unmodifiableMap(finalParameterMap);
	}

	@Override
	@NonNull
	public String getProtocol() {
		return "HTTP/1.1";
	}

	@Override
	@NonNull
	public String getScheme() {
		URI effectiveOriginUri = getEffectiveOriginUri().orElse(null);

		if (effectiveOriginUri != null && effectiveOriginUri.getScheme() != null)
			return effectiveOriginUri.getScheme().trim().toLowerCase(ROOT);

		// Honor common reverse-proxy header only when trusted; fall back to http
		if (shouldTrustForwardedHeaders()) {
			String proto = getRequest().getHeader("X-Forwarded-Proto").orElse(null);

			if (proto != null) {
				proto = proto.trim().toLowerCase(ROOT);
				if (proto.equals("https") || proto.equals("http"))
					return proto;
			}
		}

		return "http";
	}

	@Override
	@NonNull
	public String getServerName() {
		URI effectiveOriginUri = getEffectiveOriginUri().orElse(null);

		if (effectiveOriginUri != null) {
			String host = effectiveOriginUri.getHost();

			if (host == null)
				host = hostFromAuthority(effectiveOriginUri.getAuthority());

			if (host != null) {
				if (host.startsWith("[") && host.endsWith("]") && host.length() > 2)
					host = host.substring(1, host.length() - 1);

				return host;
			}
		}

		String hostHeader = getRequest().getHeader("Host").orElse(null);

		if (hostHeader != null) {
			String host = hostFromAuthority(hostHeader);

			if (host != null && !host.isBlank())
				return host;
		}

		return getLocalName();
	}

	@Override
	public int getServerPort() {
		URI effectiveOriginUri = getEffectiveOriginUri().orElse(null);

		if (effectiveOriginUri != null) {
			int port = effectiveOriginUri.getPort();
			if (port >= 0)
				return port;

			Integer authorityPort = portFromAuthority(effectiveOriginUri.getAuthority());

			if (authorityPort != null)
				return authorityPort;

			return defaultPortForScheme(effectiveOriginUri.getScheme());
		}

		String hostHeader = getRequest().getHeader("Host").orElse(null);

		if (hostHeader != null) {
			Integer hostPort = portFromAuthority(hostHeader);

			if (hostPort != null)
				return hostPort;
		}

		Integer port = getPort().orElse(null);

		if (port != null)
			return port;

		int defaultPort = defaultPortForScheme(getScheme());
		return defaultPort > 0 ? defaultPort : 0;
	}

	@Override
	@NonNull
	public BufferedReader getReader() throws IOException {
		RequestReadMethod currentReadMethod = getRequestReadMethod();

		if (currentReadMethod == RequestReadMethod.UNSPECIFIED) {
			Charset charset;
			try {
				charset = getEffectiveCharset();
			} catch (IllegalCharsetNameException | UnsupportedCharsetException failure) {
				UnsupportedEncodingException unsupported = new UnsupportedEncodingException(this.unsupportedCharsetName);
				unsupported.initCause(failure);
				throw unsupported;
			}
			setCharset(charset);
			setRequestReadMethod(RequestReadMethod.READER);
			byte[] body = this.bodyParametersAccessed ? new byte[]{} : getRequest().getBody().orElse(new byte[0]);
			InputStream inputStream = new ByteArrayInputStream(body);
			setBufferedReader(new BufferedReader(new InputStreamReader(inputStream, charset)));
			return getBufferedReader().get();
		} else if (currentReadMethod == RequestReadMethod.READER) {
			return getBufferedReader().get();
		} else {
			throw new IllegalStateException("getInputStream() has already been called for this request");
		}
	}

	@Override
	@Nullable
	public String getRemoteAddr() {
		InetAddress address = effectiveClientIpResolver().resolve().orElse(null);
		if (address != null)
			return address.getHostAddress();
		InetSocketAddress remoteAddress = getRequest().getRemoteAddress().orElse(null);
		return remoteAddress == null ? null : remoteAddress.getHostString();
	}

	@Override
	@Nullable
	public String getRemoteHost() {
		// "If the engine cannot or chooses not to resolve the hostname (to improve performance),
		// this method returns the dotted-string form of the IP address."
		return getRemoteAddr();
	}

	@Override
	public void setAttribute(@Nullable String name,
													 @Nullable Object o) {
		if (name == null)
			return;

		if (o == null)
			removeAttribute(name);
		else
			getAttributes().put(name, o);
	}

	@Override
	public void removeAttribute(@Nullable String name) {
		if (name == null)
			return;

		getAttributes().remove(name);
	}

	@Override
	@NonNull
	public Locale getLocale() {
		List<@NonNull Locale> locales = getRequest().getLocales();
		return locales.size() == 0 ? getDefault() : locales.get(0);
	}

	@Override
	@NonNull
	public Enumeration<@NonNull Locale> getLocales() {
		List<@NonNull Locale> locales = getRequest().getLocales();
		return Collections.enumeration(locales.size() == 0 ? List.of(getDefault()) : locales);
	}

	@Override
	public boolean isSecure() {
		return getScheme().equals("https");
	}

	@Override
	@Nullable
	public RequestDispatcher getRequestDispatcher(@Nullable String path) {
		// "This method returns null if the servlet container cannot return a RequestDispatcher."
		return null;
	}

	@Override
	@Deprecated
	@Nullable
	public String getRealPath(String path) {
		// "As of Version 2.1 of the Java Servlet API, use ServletContext.getRealPath(java.lang.String) instead."
		return getServletContext().getRealPath(path);
	}

	@Override
	public int getRemotePort() {
		if (shouldTrustForwardedHeaders()) {
			ForwardedClient forwardedFor = extractForwardedClientFromHeaders();

			if (forwardedFor != null) {
				Integer port = forwardedFor.getPort();
				return port == null ? 0 : port;
			}

			ForwardedClient xForwardedFor = extractXForwardedClientFromHeaders();

			if (xForwardedFor != null) {
				Integer port = xForwardedFor.getPort();
				return port == null ? 0 : port;
			}
		}

		InetSocketAddress remoteAddress = getRequest().getRemoteAddress().orElse(null);
		return remoteAddress == null ? 0 : remoteAddress.getPort();
	}

	@Override
	@NonNull
	public String getLocalName() {
		String host = getHost().orElse(null);

		if (host != null && !host.isBlank())
			return stripIpv6Brackets(host);

		return "localhost";
	}

	@Override
	@NonNull
	public String getLocalAddr() {
		String host = getHost().orElse(null);

		if (host != null) {
			String normalized = stripIpv6Brackets(host).trim();

			if (!normalized.isEmpty() && (isIpv4Literal(normalized) || isIpv6Literal(normalized)))
				return normalized;
		}

		return "127.0.0.1";
	}

	@Override
	public int getLocalPort() {
		Integer port = getPort().orElse(null);
		return port == null ? 0 : port;
	}

	@Override
	@NonNull
	public ServletContext getServletContext() {
		return this.servletContext;
	}

	@Override
	@NonNull
	public AsyncContext startAsync() throws IllegalStateException {
		throw new IllegalStateException("Soklet does not support async servlet operations");
	}

	@Override
	@NonNull
	public AsyncContext startAsync(@NonNull ServletRequest servletRequest,
																 @NonNull ServletResponse servletResponse) throws IllegalStateException {
		requireNonNull(servletRequest);
		requireNonNull(servletResponse);

		throw new IllegalStateException("Soklet does not support async servlet operations");
	}

	@Override
	public boolean isAsyncStarted() {
		return false;
	}

	@Override
	public boolean isAsyncSupported() {
		return false;
	}

	@Override
	@NonNull
	public AsyncContext getAsyncContext() {
		throw new IllegalStateException("Soklet does not support async servlet operations");
	}

	@Override
	@NonNull
	public DispatcherType getDispatcherType() {
		// Currently Soklet does not support RequestDispatcher, so this is safe to hardcode
		return DispatcherType.REQUEST;
	}
}
