// W3C Trace Context (https://www.w3.org/TR/trace-context/) propagation for the mock API.
//
// This is NOT the OpenTelemetry SDK. Spans are recorded as span-shaped JSON whose attribute names follow
// OpenTelemetry semantic conventions v1.30.0 (HTTP server and messaging/Kafka, both "Experimental" for
// messaging in that release). They are OTel-compatible metadata that tests can fetch and evaluate.
//
// Privacy rule: spans carry identifiers, routes, status codes, topic/partition/offset and event ids only.
// No request/response bodies, no event payloads, no Authorization header, no query strings.

const crypto = require('crypto');

const SEMCONV_VERSION = '1.30.0';
const TRACEPARENT_PATTERN = /^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$/;
const ZERO_TRACE_ID = '0'.repeat(32);
const ZERO_SPAN_ID = '0'.repeat(16);
const MAX_SPANS = Number.parseInt(process.env.TRACE_BUFFER_MAX_SPANS || '5000', 10);

const spans = [];

function newTraceId() {
  return crypto.randomBytes(16).toString('hex');
}

function newSpanId() {
  return crypto.randomBytes(8).toString('hex');
}

function parseTraceparent(header) {
  if (typeof header !== 'string') {
    return null;
  }
  // W3C Trace Context level 1: lowercase hex only and no padding; anything else is ignored (new root trace).
  const match = TRACEPARENT_PATTERN.exec(header);
  if (!match || match[1] === ZERO_TRACE_ID || match[2] === ZERO_SPAN_ID) {
    return null;
  }
  return { traceId: match[1], parentSpanId: match[2], traceFlags: match[3] };
}

function formatTraceparent(traceId, spanId, traceFlags = '01') {
  return `00-${traceId}-${spanId}-${traceFlags}`;
}

function nowUnixNano() {
  return (BigInt(Date.now()) * 1000000n).toString();
}

function recordSpan(span) {
  spans.push(span);
  if (spans.length > MAX_SPANS) {
    spans.splice(0, spans.length - MAX_SPANS);
  }
}

function startSpan({ traceId, parentSpanId, name, kind, attributes }) {
  return {
    traceId,
    spanId: newSpanId(),
    parentSpanId: parentSpanId || null,
    name,
    kind,
    startTimeUnixNano: nowUnixNano(),
    endTimeUnixNano: null,
    attributes: { ...attributes },
    status: { code: 'UNSET' },
    resource: { 'service.name': 'ai-kafka-validator-mock-api' },
    schemaUrl: `https://opentelemetry.io/schemas/${SEMCONV_VERSION}`
  };
}

function endSpan(span, { error } = {}) {
  span.endTimeUnixNano = nowUnixNano();
  if (error) {
    span.status = { code: 'ERROR' };
    span.attributes['error.type'] = error.name || 'Error';
  }
  recordSpan(span);
  return span;
}

function spansForTrace(traceId) {
  return spans.filter(span => span.traceId === traceId);
}

// Express middleware: continue the caller's trace (or start one), expose it on req.traceContext and
// answer with a `traceresponse` header so the caller can join HTTP request and server span.
function traceMiddleware(req, res, next) {
  if (req.path === '/health' || req.path.startsWith('/__traces')) {
    return next();
  }

  const incoming = parseTraceparent(req.headers.traceparent);
  const traceId = incoming ? incoming.traceId : newTraceId();
  const traceFlags = incoming ? incoming.traceFlags : '01';
  const span = startSpan({
    traceId,
    parentSpanId: incoming ? incoming.parentSpanId : null,
    name: req.method,
    kind: 'SERVER',
    attributes: {
      'http.request.method': req.method,
      'url.path': req.path,
      'url.scheme': 'http',
      'trace.context.incoming': incoming ? 'w3c-traceparent' : 'none (new root)'
    }
  });

  req.traceContext = { traceId, spanId: span.spanId, traceFlags };
  res.setHeader('traceresponse', formatTraceparent(traceId, span.spanId, traceFlags));

  res.on('finish', () => {
    const route = req.route && req.route.path ? `${req.baseUrl || ''}${req.route.path}` : null;
    if (route) {
      span.attributes['http.route'] = route;
      span.name = `${req.method} ${route}`;
    }
    span.attributes['http.response.status_code'] = res.statusCode;
    if (res.statusCode >= 500) {
      span.status = { code: 'ERROR' };
      span.attributes['error.type'] = String(res.statusCode);
    }
    endSpan(span);
  });

  return next();
}

module.exports = {
  SEMCONV_VERSION,
  endSpan,
  formatTraceparent,
  newTraceId,
  parseTraceparent,
  spansForTrace,
  startSpan,
  traceMiddleware
};
