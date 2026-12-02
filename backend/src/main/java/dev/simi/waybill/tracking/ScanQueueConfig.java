package dev.simi.waybill.tracking;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The scan queue's topology, declared by the app at startup so it lives next to the code
 * that uses it (architecture.md, "Queue"). A queue's arguments can't change once it
 * exists: changing one here means a new queue name, or deleting the old queue once it is
 * empty.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IngestProperties.class)
class ScanQueueConfig {

	static final String EXCHANGE = "tracking.scans";

	static final String ROUTING_KEY = "scan";

	static final String QUEUE = "tracking.scans.ingest";

	static final String DEAD_EXCHANGE = "tracking.scans.dead";

	static final String DEAD_QUEUE = "tracking.scans.dead";

	/**
	 * Bag closings and bag scans, on their own queue: one can stand for thousands of item
	 * writes, too heavy to share a scan batch. Its own dead queue too, so a replay moves
	 * bags back to the bag queue and scans to the scan queue.
	 */
	static final String BAG_ROUTING_KEY = "bag";

	static final String BAG_QUEUE = "tracking.bags.ingest";

	static final String BAG_DEAD_EXCHANGE = "tracking.bags.dead";

	static final String BAG_DEAD_QUEUE = "tracking.bags.dead";

	/**
	 * Redeliveries before the broker parks a scan on its own. Only reached when a
	 * consumer dies holding it again and again (a scan that crashes the process): every
	 * failure the consumer understands is parked or retried in place.
	 */
	static final int DELIVERY_LIMIT = 10;

	@Bean
	Declarables scanTopology() {
		// Quorum queues: replicated once there is a cluster, and durable on one node.
		// At-least-once dead-lettering, so a scan the broker parks can't be lost in
		// between; it requires reject-publish overflow.
		Queue ingest = ingestQueue(QUEUE, DEAD_EXCHANGE);
		Queue dead = QueueBuilder.durable(DEAD_QUEUE).quorum().build();
		Queue bagIngest = ingestQueue(BAG_QUEUE, BAG_DEAD_EXCHANGE);
		Queue bagDead = QueueBuilder.durable(BAG_DEAD_QUEUE).quorum().build();
		DirectExchange exchange = new DirectExchange(EXCHANGE);
		FanoutExchange deadExchange = new FanoutExchange(DEAD_EXCHANGE);
		FanoutExchange bagDeadExchange = new FanoutExchange(BAG_DEAD_EXCHANGE);
		return new Declarables(exchange, ingest, BindingBuilder.bind(ingest).to(exchange).with(ROUTING_KEY),
				deadExchange, dead, BindingBuilder.bind(dead).to(deadExchange), bagIngest,
				BindingBuilder.bind(bagIngest).to(exchange).with(BAG_ROUTING_KEY), bagDeadExchange, bagDead,
				BindingBuilder.bind(bagDead).to(bagDeadExchange));
	}

	private static Queue ingestQueue(String name, String deadExchange) {
		return QueueBuilder.durable(name)
			.quorum()
			.deliveryLimit(DELIVERY_LIMIT)
			.deadLetterExchange(deadExchange)
			.overflow(QueueBuilder.Overflow.rejectPublish)
			.withArgument("x-dead-letter-strategy", "at-least-once")
			.build();
	}

	@Bean
	SimpleRabbitListenerContainerFactory scanListenerFactory(ConnectionFactory connectionFactory,
			IngestProperties properties) {
		SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
		factory.setConnectionFactory(connectionFactory);
		factory.setBatchListener(true);
		factory.setConsumerBatchEnabled(true);
		factory.setBatchSize(properties.batchSize());
		factory.setBatchReceiveTimeout(properties.receiveTimeout().toMillis());
		factory.setPrefetchCount(properties.prefetch());
		factory.setConcurrentConsumers(properties.concurrency());
		factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
		return factory;
	}

	/**
	 * One message at a time: a closing can be a few hundred KB, and one bag already makes
	 * a batch of item writes.
	 */
	@Bean
	SimpleRabbitListenerContainerFactory bagListenerFactory(ConnectionFactory connectionFactory,
			IngestProperties properties) {
		SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
		factory.setConnectionFactory(connectionFactory);
		factory.setPrefetchCount(1);
		factory.setConcurrentConsumers(properties.bagConcurrency());
		factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
		return factory;
	}

}
