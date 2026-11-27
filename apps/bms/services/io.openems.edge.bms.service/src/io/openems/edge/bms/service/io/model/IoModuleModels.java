package io.openems.edge.bms.service.io.model;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;

/** Typed configuration and authoritative relay readback, never browser-derived state. */
public final class IoModuleModels {
	private IoModuleModels() {}
	public static final List<String> DATA_ALARMS = Arrays.stream(Alarm.values())
			.filter(a -> a != Alarm.SENSOR_MODULE_FAILURE).map(Enum::name).toList();
	public enum Mode { AUTO, MANUAL_TEST }
	public record Slot(String stringKey, List<String> dataAlarmTypes) {
		public Slot {
			if (stringKey != null && (stringKey.isBlank() || !stringKey.matches("str[1-9][0-9]*")))
				throw new IllegalArgumentException("Invalid string key");
			if (dataAlarmTypes == null || !DATA_ALARMS.containsAll(dataAlarmTypes)
					|| new LinkedHashSet<>(dataAlarmTypes).size() != dataAlarmTypes.size())
				throw new IllegalArgumentException("Invalid data alarm selection");
			dataAlarmTypes = List.copyOf(dataAlarmTypes);
		}
		public Set<Alarm> alarms() {
			var result = new LinkedHashSet<Alarm>();
			for (var name : dataAlarmTypes) result.add(Alarm.valueOf(name));
			return Set.copyOf(result);
		}
	}
	public record Config(long version, boolean enabled, String portName, int baudRate, int dataBits,
			String parity, String stopBits, int unitId, List<Slot> slots) {
		public Config {
			if (version < 0 || unitId < 1 || unitId > 254) throw new IllegalArgumentException("Unit ID must be between 1 and 254");
			if (baudRate<=0 || dataBits<5 || dataBits>8 || !List.of("NONE","EVEN","ODD","MARK","SPACE").contains(parity)
					|| !List.of("ONE","ONE_POINT_FIVE","TWO").contains(stopBits))throw new IllegalArgumentException("Unsupported serial format");
			if(enabled&&!supportsIoFormat(baudRate,dataBits,parity,stopBits))throw new IllegalArgumentException("I/O requires 2400/4800/9600/19200/38400 baud, 8 data bits, NONE/EVEN/ODD parity and ONE/TWO stop bits; configure the PORT in Serial & TCP");
			if (portName == null || (enabled && portName.isBlank()) || portName.length() > 512
					|| portName.chars().anyMatch(c -> c < 32)) throw new IllegalArgumentException("Invalid serial port");
			if (slots == null || slots.size() != 2 || slots.stream().anyMatch(java.util.Objects::isNull))
				throw new IllegalArgumentException("Exactly two string slots are required");
			if (slots.get(0).stringKey() != null && slots.get(0).stringKey().equals(slots.get(1).stringKey()))
				throw new IllegalArgumentException("String slots must be different");
			slots = List.copyOf(slots);
		}
		public static Config defaults() { return new Config(0,false,"/dev/ttyS9",9600,8,"NONE","ONE",254,
				List.of(new Slot(null,DATA_ALARMS),new Slot(null,DATA_ALARMS))); }
		public Config withVersion(long value) { return new Config(value,enabled,portName,baudRate,dataBits,parity,stopBits,unitId,slots); }
	}
	public static boolean supportsIoFormat(int baud,int bits,String parity,String stop) {
		return List.of(2400,4800,9600,19200,38400).contains(baud)&&bits==8&&List.of("NONE","EVEN","ODD").contains(parity)&&List.of("ONE","TWO").contains(stop);
	}
	public record Connection(boolean enabled,String portName,int unitId) {}
	public record SerialSettings(String portId,int baudRate,int dataBits,String parity,String stopBits) {
		public SerialSettings {
			if(!List.of("modbus0","modbus1","modbus2").contains(portId)||!supportsIoFormat(baudRate,dataBits,parity,stopBits))throw new IllegalArgumentException("Unsupported I/O serial PORT or format");
		}
	}
	public record Port(String portName,String displayName,boolean available,boolean selected,List<String> ownerIds,String reason) {}
	public record StringOption(String stringKey,String alias) {}
	public record Input(int channel,Boolean value) {}
	public record Output(int channel,String stringKey,String kind,Boolean actual,Boolean desired,boolean confirmed,
			boolean pending,String sourceState,List<String> activeAlarms) {}
	public record Status(Mode mode,long modeVersion,String connection,boolean sourceReady,String lastReadAt,
			String lastError,List<Input> inputs,List<Output> outputs,ConnectionTest connectionTest) {
		public Status(Mode mode,long modeVersion,String connection,boolean sourceReady,String lastReadAt,
				String lastError,List<Input> inputs,List<Output> outputs) {this(mode,modeVersion,connection,sourceReady,lastReadAt,lastError,inputs,outputs,null);}
	}
	public record ConnectionTestEntry(String timestamp,String step,String message) {}
	public record ConnectionTest(String runId,long configVersion,String status,String startedAt,String finishedAt,List<ConnectionTestEntry> log) {}
	public record Envelope(Config config,Status status,List<Port> ports,List<StringOption> strings,List<String> dataAlarmTypes) {}
}
