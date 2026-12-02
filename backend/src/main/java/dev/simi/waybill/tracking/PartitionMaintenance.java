package dev.simi.waybill.tracking;

import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps the monthly partitions of the tracking tables ready ahead of time. An event for a
 * month with no partition can't be written, so running out is an outage, and the gauge is
 * what an alert watches (architecture.md, "Schema (increment 8)").
 */
@Component
@EnableConfigurationProperties(PartitionProperties.class)
class PartitionMaintenance {

	private static final String ENSURE = "SELECT tracking.ensure_partitions(:monthsAhead)";

	// Future months only, by name: partitions are named <table>_YYYY_MM. The lowest of
	// the
	// tables, since an event needs item and tracking_event, a bag's manifest bag_item.
	private static final String MONTHS_READY = """
			SELECT least(
			    (SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
			     WHERE i.inhparent = 'tracking.item'::regclass
			       AND c.relname > 'item_' || to_char(now() AT TIME ZONE 'UTC', 'YYYY_MM')),
			    (SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
			     WHERE i.inhparent = 'tracking.tracking_event'::regclass
			       AND c.relname > 'tracking_event_' || to_char(now() AT TIME ZONE 'UTC', 'YYYY_MM')),
			    (SELECT count(*) FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
			     WHERE i.inhparent = 'tracking.bag_item'::regclass
			       AND c.relname > 'bag_item_' || to_char(now() AT TIME ZONE 'UTC', 'YYYY_MM')))
			""";

	private static final Logger log = LoggerFactory.getLogger(PartitionMaintenance.class);

	private final JdbcClient jdbc;

	private final int monthsAhead;

	private final Counter failures;

	// NaN until the first check, so an alert on "below 2" doesn't fire during startup.
	private volatile double monthsReady = Double.NaN;

	PartitionMaintenance(JdbcClient jdbc, PartitionProperties properties, MeterRegistry meterRegistry) {
		this.jdbc = jdbc;
		this.monthsAhead = properties.monthsAhead();
		Gauge.builder("tracking.partitions.months.ready", this, maintenance -> maintenance.monthsReady)
			.description("Future months with every tracking partition in place")
			.register(meterRegistry);
		this.failures = Counter.builder("tracking.partitions.check.failures")
			.description("Partition checks that failed, for example on a lock timeout")
			.register(meterRegistry);
	}

	// Runs at startup and then hourly on every replica; ensure_partitions serializes them
	// with an advisory lock, and a check with nothing to create is two catalog reads.
	// Each statement runs on its own in autocommit, which ensure_partitions needs: its
	// lock_timeout lasts to the end of the transaction.
	@Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
	void check() {
		try {
			int created = jdbc.sql(ENSURE).param("monthsAhead", monthsAhead).query(Integer.class).single();
			if (created > 0) {
				log.info("created {} tracking partitions", created);
			}
			monthsReady = jdbc.sql(MONTHS_READY).query(Integer.class).single();
		}
		catch (DataAccessException ex) {
			// A lock timeout or the database being away. The next check tries again, and
			// the months already in place cover the gap.
			failures.increment();
			log.warn("tracking partition check failed", ex);
		}
	}

}
