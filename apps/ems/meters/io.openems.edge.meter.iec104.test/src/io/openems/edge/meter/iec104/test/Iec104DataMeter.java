package io.openems.edge.meter.iec104.test;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.component.annotations.ReferencePolicyOption;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.common.exceptions.OpenemsException;
import io.openems.common.types.OpenemsType;
import io.openems.edge.bridge.iec104.api.AbstractOpenemsIec104Component;
import io.openems.edge.bridge.iec104.api.Iec104Bridge;
import io.openems.edge.bridge.iec104.api.Iec104Component;
import io.openems.edge.bridge.iec104.api.Iec104Protocol;
import io.openems.edge.bridge.iec104.api.element.Iec104FloatElement;
import io.openems.edge.common.channel.Doc;
import io.openems.edge.common.component.OpenemsComponent;

/** Reads the station's M_ME_NC_1 measurements as read-only channels. */
@Designate(ocd = Iec104DataConfig.class, factory = true)
@Component(name = "Meter.IEC104.Data", service = OpenemsComponent.class, immediate = true,
		configurationPolicy = ConfigurationPolicy.REQUIRE)
public class Iec104DataMeter extends AbstractOpenemsIec104Component {

	private static final Logger LOG = LoggerFactory.getLogger(Iec104DataMeter.class);

	private enum ChannelId implements io.openems.edge.common.channel.ChannelId {
		DATA_1(16386),
		DATA_2(16390),
		DATA_3(16391),
		DATA_4(16395),
		DATA_5(16392),
		DATA_6(16385),
		DATA_7(16387),
		DATA_8(16388),
		DATA_9(16389),
		DATA_10(16393),
		DATA_11(16394),
		DATA_12(16396),
		DATA_13(16403),
		DATA_14(16404),
		DATA_15(16402),
		DATA_16(16410),
		DATA_17(16411),
		DATA_18(16409),
		DATA_19(16405);

		private final int ioa;
		private final Doc doc;

		ChannelId(int ioa) {
			this.ioa = ioa;
			this.doc = Doc.of(OpenemsType.FLOAT).text(this.name().replace("DATA_", "Data "));
		}

		@Override
		public Doc doc() {
			return this.doc;
		}
	}

	@Reference
	private ConfigurationAdmin cm;

	private int commonAddress;

	public Iec104DataMeter() {
		super(OpenemsComponent.ChannelId.values(), Iec104Component.ChannelId.values(), ChannelId.values());
	}

	@Activate
	void activate(ComponentContext context, Iec104DataConfig config) throws OpenemsException {
		this.commonAddress = config.commonAddress();
		super.activate(context, config.id(), config.alias(), config.enabled(), this.cm, "Iec104Bridge", config.bridge_id());
	}

	@Deactivate
	@Override
	protected void deactivate() {
		super.deactivate();
	}

	@Reference(cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC,
			policyOption = ReferencePolicyOption.GREEDY)
	@Override
	protected void setIec104Bridge(Iec104Bridge bridge) {
		super.setIec104Bridge(bridge);
	}

	@Override
	protected void unsetIec104Bridge(Iec104Bridge bridge) {
		super.unsetIec104Bridge(bridge);
	}

	@Override
	public int getCommonAddress() {
		return this.commonAddress;
	}

	@Override
	protected Iec104Protocol defineIec104Protocol() {
		var channelIds = ChannelId.values();
		var elements = new Iec104FloatElement[channelIds.length];
		for (int i = 0; i < channelIds.length; i++) {
			var channelId = channelIds[i];
			var channel = this.channel(channelId);
			var element = new Iec104FloatElement(channelId.ioa);
			element.onUpdateCallback(value -> {
				channel.setNextValue(value);
				LOG.info("[{}] ASDU {} IOA {} {} = {}", this.id(), this.getCommonAddress(), channelId.ioa,
						channelId.doc().getText(), value);
			});
			elements[i] = element;
		}
		return new Iec104Protocol(elements);
	}
}
