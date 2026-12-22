const crypto = require('crypto');
const { Kafka, logLevel } = require('kafkajs');
const { endSpan, formatTraceparent, startSpan } = require('./tracing');

const bootstrapServers = (process.env.KAFKA_BOOTSTRAP_SERVERS || 'localhost:9092')
  .split(',')
  .map(server => server.trim())
  .filter(Boolean);
const clientTopic = process.env.KAFKA_CLIENT_EVENTS_TOPIC || 'client-events';
const accountTopic = process.env.KAFKA_ACCOUNT_EVENTS_TOPIC || 'account-events';
const portfolioTopic = process.env.KAFKA_PORTFOLIO_EVENTS_TOPIC || 'portfolio-events';
const transactionTopic = process.env.KAFKA_TRANSACTION_EVENTS_TOPIC || 'transaction-events';
const FRAMEWORK_PREFIX = '[AI-KAFKA-VALIDATOR]';

// Envelope contract version. 1.1 adds eventId, schemaVersion and correlationId to the 1.0 shape;
// consumers that ignore unknown fields (the Java test consumers do) are unaffected.
const SCHEMA_VERSION = '1.1';

// Test-only fault injection. Never set by `npm start`, the Docker images or the normal suite; only the
// `start:seeded-schema-drift` script (or an explicit SEEDED_EVENT_FAULT) enables it.
const SEEDED_FAULTS = {
  'transaction-amount-as-string':
    'TRANSACTION_* events carry payload.amount as a string while the HTTP response keeps the integer'
};
const seededFaultArgument = process.argv.find(argument => argument.startsWith('--seeded-fault='));
const activeSeededFault = (seededFaultArgument ? seededFaultArgument.split('=')[1] : process.env.SEEDED_EVENT_FAULT) || null;
if (activeSeededFault && !SEEDED_FAULTS[activeSeededFault]) {
  throw new Error(`Unknown seeded fault '${activeSeededFault}'. Known: ${Object.keys(SEEDED_FAULTS).join(', ')}`);
}
if (activeSeededFault) {
  console.warn(`${FRAMEWORK_PREFIX}[SEEDED FAULT ACTIVE] ${activeSeededFault}: ${SEEDED_FAULTS[activeSeededFault]} (test-only)`);
}

const kafka = new Kafka({
  clientId: 'ai-kafka-validator-mock-service',
  brokers: bootstrapServers,
  logLevel: logLevel.NOTHING
});

const producer = kafka.producer();
let connectPromise;

function withEnvelopeMetadata(event, traceContext) {
  event.eventId = crypto.randomUUID();
  event.schemaVersion = SCHEMA_VERSION;
  if (traceContext) {
    // Business correlation for consumers that do not read Kafka headers; equals the W3C trace id.
    event.correlationId = traceContext.traceId;
  }
  return event;
}

function applySeededFault(entityType, payload) {
  if (activeSeededFault === 'transaction-amount-as-string'
      && entityType === 'TRANSACTION' && payload && typeof payload.amount === 'number') {
    return { ...payload, amount: String(payload.amount) };
  }
  return payload;
}

function buildEvent(eventType, clientId, payload, traceContext) {
  const event = {
    eventType,
    entityType: 'CLIENT',
    clientId: String(clientId),
    timestamp: new Date().toISOString()
  };

  if (payload) {
    event.payload = payload;
  }

  return withEnvelopeMetadata(event, traceContext);
}

async function connectProducer() {
  if (!connectPromise) {
    connectPromise = producer.connect()
      .then(() => {
        console.log(`${FRAMEWORK_PREFIX}[Kafka] Producer connected to ${bootstrapServers.join(', ')} and ready for topics ${[
          clientTopic,
          accountTopic,
          portfolioTopic,
          transactionTopic
        ].join(', ')}`);
      })
      .catch(error => {
        connectPromise = null;
        throw error;
      });
  }

  return connectPromise;
}

async function publishClientEvent(eventType, clientId, payload, traceContext) {
  const event = buildEvent(eventType, clientId, payload, traceContext);

  await connectProducer();
  await sendMessage(clientTopic, clientId, event, traceContext);

  console.log(`${FRAMEWORK_PREFIX}[Kafka] Published ${eventType} for clientId=${clientId} to topic=${clientTopic}`);
}

function buildEntityEvent(eventType, entityType, entityId, payload, traceContext) {
  const event = {
    eventType,
    entityType,
    entityId: String(entityId),
    timestamp: new Date().toISOString()
  };

  if (payload) {
    event.payload = applySeededFault(entityType, payload);
  }

  return withEnvelopeMetadata(event, traceContext);
}

// One PRODUCER span per send (semconv v1.30.0 messaging attributes). The W3C traceparent header names
// this span as the parent, so a consumer can continue the same trace from the Kafka record alone.
async function sendMessage(topic, key, event, traceContext) {
  await connectProducer();
  const span = traceContext
    ? startSpan({
      traceId: traceContext.traceId,
      parentSpanId: traceContext.spanId,
      name: `send ${topic}`,
      kind: 'PRODUCER',
      attributes: {
        'messaging.system': 'kafka',
        'messaging.operation.type': 'send',
        'messaging.operation.name': 'send',
        'messaging.destination.name': topic,
        'messaging.kafka.message.key': String(key),
        'messaging.message.id': event.eventId,
        'messaging.client.id': 'ai-kafka-validator-mock-service'
      }
    })
    : null;
  const headers = span ? { traceparent: formatTraceparent(span.traceId, span.spanId, traceContext.traceFlags) } : undefined;

  try {
    const metadata = await producer.send({
      topic,
      messages: [
        {
          key: String(key),
          value: JSON.stringify(event),
          headers
        }
      ]
    });
    if (span && metadata && metadata[0]) {
      span.attributes['messaging.destination.partition.id'] = String(metadata[0].partition);
      span.attributes['messaging.kafka.offset'] = Number(metadata[0].baseOffset);
    }
    if (span) {
      endSpan(span);
    }
  } catch (error) {
    if (span) {
      endSpan(span, { error });
    }
    throw error;
  }
}

async function publishEntityEvent(topic, eventType, entityType, entityId, payload, traceContext) {
  const event = buildEntityEvent(eventType, entityType, entityId, payload, traceContext);

  await sendMessage(topic, entityId, event, traceContext);
  console.log(`${FRAMEWORK_PREFIX}[Kafka] Published ${eventType} for entityType=${entityType} entityId=${entityId} to topic=${topic}`);
}

async function disconnectProducer() {
  if (connectPromise) {
    await producer.disconnect();
    connectPromise = null;
    console.log(`${FRAMEWORK_PREFIX}[Kafka] Producer disconnected`);
  }
}

module.exports = {
  SCHEMA_VERSION,
  activeSeededFault,
  connectProducer,
  disconnectProducer,
  publishClientEvent,
  publishEntityEvent,
  topics: {
    client: clientTopic,
    account: accountTopic,
    portfolio: portfolioTopic,
    transaction: transactionTopic
  }
};
