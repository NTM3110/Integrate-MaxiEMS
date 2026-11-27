package io.openems.edge.bms.service.history.implement;

import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService;
import io.openems.edge.bms.service.history.implement.persistence.Section14Store;
import io.openems.edge.bms.service.history.implement.persistence.R3HistoryCheckpointStore;
import io.openems.edge.bms.service.history.implement.persistence.R3HistoryReader;
import io.openems.edge.bms.service.history.implement.persistence.R3HistoryAggregateReader;
import io.openems.edge.bms.service.monitoring.contracts.BmsMonitoringSnapshotProvider;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Isolated worker evaluates section-14 reasons; it does not append on every poll. */
@Component(name="Bms.Monitoring.Section14",service=Section14HistoryService.class,immediate=true)
@Designate(ocd = Section14HistoryWriter.Config.class)
public final class Section14HistoryWriter implements Section14HistoryService {
	private static final Logger LOG=LoggerFactory.getLogger(Section14HistoryWriter.class);
	@Reference private BmsDatabase database;
	private final CopyOnWriteArrayList<BmsMonitoringSnapshotProvider> providers=new CopyOnWriteArrayList<>();
	private ScheduledExecutorService executor;
	private int fastMinutes;
	private int fastLimitMinutes;

	@ObjectClassDefinition(name = "BMS measurement history")
	public @interface Config {
		int fastMinutes() default Section14Selector.DEFAULT_FAST_MINUTES;
		int fastLimitMinutes() default Section14Selector.DEFAULT_FAST_LIMIT_MINUTES;
	}
	@Reference(service=BmsMonitoringSnapshotProvider.class,cardinality=ReferenceCardinality.MULTIPLE,policy=ReferencePolicy.DYNAMIC)
	protected void addMonitoringProvider(BmsMonitoringSnapshotProvider provider){this.providers.addIfAbsent(provider);}
	protected void removeMonitoringProvider(BmsMonitoringSnapshotProvider provider){this.providers.remove(provider);}
	@Activate protected void activate(Config config){
		if (config.fastMinutes() < 1 || config.fastMinutes() > 60 || config.fastLimitMinutes() < 1) {
			throw new IllegalArgumentException("Invalid BMS history fast interval or time limit");
		}
		this.fastMinutes = config.fastMinutes();
		this.fastLimitMinutes = config.fastLimitMinutes();
		this.executor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"bms-section14-writer");t.setDaemon(true);return t;});
		this.executor.scheduleWithFixedDelay(this::poll,0,5,TimeUnit.SECONDS);
	}
	@Deactivate protected void deactivate(){if(this.executor!=null)this.executor.shutdownNow();}
	private void poll(){
		if(!this.database.isAvailable())return;
		var r3 = this.database.usesR3Schema();
		for(var provider:this.providers)try{
			var frame=provider.latestFrame();if(frame==null||!provider.stringKey().equals(frame.stringKey()))continue;
			if (r3) {
				new R3HistoryCheckpointStore(this.database).persist(frame, provider.currentDeadbandA(),
						provider.snapshotFreshnessSeconds(), Instant.now(), this.fastMinutes, this.fastLimitMinutes);
			} else {
				new Section14Store(this.database).persist(frame, provider.currentDeadbandA(),
						provider.snapshotFreshnessSeconds(), Instant.now(), this.fastMinutes, this.fastLimitMinutes);
			}
		}catch(Exception error){LOG.warn("Section14 persistence unavailable for [{}]",provider.stringKey(),error);}
	}
	@Override public Page list(Filter filter)throws SQLException{return this.database.usesR3Schema()
			? new R3HistoryReader(this.database).list(filter) : new Section14Store(this.database).list(filter);}
	@Override public Detail get(long id)throws SQLException{return this.database.usesR3Schema()
			? new R3HistoryReader(this.database).get(id) : new Section14Store(this.database).get(id);}
	@Override public AggregatePage aggregate(AggregateFilter filter) throws SQLException {
		if (!this.database.usesR3Schema()) return Section14HistoryService.super.aggregate(filter);
		return new R3HistoryAggregateReader(this.database).aggregate(filter);
	}
}
