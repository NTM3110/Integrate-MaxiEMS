package io.openems.edge.bms.service.io.implement;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.*;
import org.osgi.service.metatype.annotations.Designate;
import org.osgi.service.cm.ConfigurationAdmin;
import com.ghgande.j2mod.modbus.msg.*;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bridge.modbus.api.*;
import io.openems.edge.bridge.modbus.api.element.CoilElement;
import io.openems.edge.bridge.modbus.api.task.*;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.common.taskmanager.Priority;

/** Vendor register map only. All tasks run in the existing BMS port worker's exclusive I/O role. */
@Designate(ocd=IoDeviceConfig.class,factory=true)
@Component(name="BMS.IoModule.Device",immediate=true,configurationPolicy=ConfigurationPolicy.REQUIRE,
		service={LonhandIoDevice.class,OpenemsComponent.class,ModbusComponent.class})
public class LonhandIoDevice extends AbstractOpenemsModbusComponent implements io.openems.edge.bms.bridge.modbus.api.BmsModbusAuxiliaryComponent {
	@Reference private ConfigurationAdmin configurationAdmin;
	@Reference private BmsIoModuleServiceImpl owner;
	private long epoch;
	private boolean counted;
	private volatile Object registration;
	private ModbusProtocol registeredProtocol;
	private BridgeModbus registeredBridge;
	public LonhandIoDevice() {super(OpenemsComponent.ChannelId.values(),ModbusComponent.ChannelId.values());}
	@Reference(policy=ReferencePolicy.STATIC,cardinality=ReferenceCardinality.MANDATORY,target="(id=modbus2)")
	@Override protected void setModbus(BridgeModbus bridge) {
		if(!java.util.List.of("modbus0","modbus1","modbus2").contains(bridge.id()) || !(bridge instanceof io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge))
			throw new IllegalArgumentException("I/O requires an existing onboard BMS serial bridge");
		registeredBridge=bridge;super.setModbus(bridge);
	}
	@Override protected void unsetModbus(BridgeModbus bridge) {detach(bridge);}
	private void detach(BridgeModbus bridge) {
		if(bridge==null||bridge!=registeredBridge)return;
		registration=null;if(getBridgeModbus()==bridge)super.setModbus(null);
		if(registeredProtocol!=null)((io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge)bridge).removeAuxiliaryProtocol(id(),registeredProtocol);
	}
	@Activate protected void activate(ComponentContext context,IoDeviceConfig config) throws OpenemsException {
		this.epoch=config.configVersion();this.registration=new Object();
		if(!"ioLonhand0".equals(config.id())||!java.util.List.of("modbus0","modbus1","modbus2").contains(config.modbus_id())||config.unitId()<1||config.unitId()>254)
			throw new IllegalArgumentException("Invalid managed I/O component identity");
		if(config.enabled()&&owner.runtime().transportVersion()!=epoch)throw new IllegalStateException("Stale I/O driver activation: transport version has changed");
		if(config.enabled()) {owner.driverStarted();counted=true;}
		try {
			if(super.activate(context,config.id(),config.alias(),config.enabled(),config.unitId(),configurationAdmin,"Modbus",config.modbus_id()))return;
		}catch(Exception e) {if(counted){owner.driverStopped();counted=false;}throw e;}
	}
	@Deactivate @Override protected void deactivate() {
		this.registration=null;detach(registeredBridge);
		super.deactivate();
		if(counted) {owner.runtime().failure(epoch,"I/O connection stopped");owner.driverStopped();counted=false;}
	}
	@Override protected ModbusProtocol defineModbusProtocol() {
		var lease=registration;java.util.function.BooleanSupplier active=()->lease!=null&&registration==lease;
		registeredProtocol=new ModbusProtocol(this,new IoReadTask(owner.runtime(),epoch,true,active),new IoReadTask(owner.runtime(),epoch,false,active),
				new IoWriteTask(owner.runtime(),epoch,active));return registeredProtocol;
	}
	static CoilElement[] elements() {return new CoilElement[]{new CoilElement(0),new CoilElement(1),new CoilElement(2),new CoilElement(3)};}
	static boolean bridgeMatches(AbstractModbusBridge bridge,io.openems.edge.bms.service.io.model.IoModuleModels.Config c) {
		return bridge instanceof BridgeModbusSerial serial
				&& io.openems.edge.bms.service.serial.implement.SerialResourceGate.samePort(serial.getPortName(),c.portName())
				&& io.openems.edge.bms.service.io.model.IoModuleModels.supportsIoFormat(serial.getBaudrate(),serial.getDatabits(),serial.getParity()==null?"":serial.getParity().name(),serial.getStopbits()==null?"":serial.getStopbits().name());
	}
	static String signature(AbstractModbusBridge bridge) {
		var s=(BridgeModbusSerial)bridge;return bridge.id()+"|"+s.getPortName()+"|"+s.getBaudrate()+"|"+s.getDatabits()+"|"+s.getParity()+"|"+s.getStopbits();
	}
	static ModbusResponse transaction(AbstractModbusBridge bridge,ModbusRequest request,int unit) throws Exception {
		request.setUnitID(unit);
		var transaction=bridge.getNewModbusTransaction();
		if(transaction==null)throw new OpenemsException("I/O bridge is stopped");
		transaction.setRetries(0);transaction.setRequest(request);transaction.execute();
		var response=transaction.getResponse();
		if(response==null||response.getUnitID()!=unit)throw new OpenemsException("I/O response address did not match");
		return response;
	}
	static final class IoReadTask extends AbstractTask<ModbusRequest,ModbusResponse> implements ReadTask {
		private final IoRuntime runtime;private final long epoch;private final boolean coils;private final java.util.function.BooleanSupplier active;
		IoReadTask(IoRuntime runtime,long epoch,boolean coils) {this(runtime,epoch,coils,()->true);}
		IoReadTask(IoRuntime runtime,long epoch,boolean coils,java.util.function.BooleanSupplier active) {
			super(coils?"LonhandReadRelays":"LonhandReadInputs",v->{},ModbusResponse.class,0,elements());
			this.runtime=runtime;this.epoch=epoch;this.coils=coils;this.active=active;
		}
		@Override public Priority getPriority(){return Priority.HIGH;}
		@Override public ExecuteState execute(AbstractModbusBridge bridge) {
			synchronized(runtime) {
			 synchronized(bridge) {
				if(!active.getAsBoolean()||!runtime.epoch(epoch))return ExecuteState.NO_OP;
				runtime.observeTransport(epoch,signature(bridge));
				if(!bridgeMatches(bridge,runtime.config()) || !Integer.valueOf(runtime.config().unitId()).equals(getParent().getUnitId())) {runtime.testFailure(epoch,new IllegalStateException("Active I/O bridge settings or unit address do not match saved configuration"));runtime.failure(epoch,"Selected PORT settings are unsupported or the driver is bound to the wrong PORT");return ExecuteState.NO_OP;}
				try {
					runtime.validatePort();
					runtime.testLog(coils?"FC01_SEND":"FC02_SEND",coils?"Reading four output coils from address 0":"Reading four digital inputs from address 0");
					ModbusRequest request=coils?new ReadCoilsRequest(0,4):new ReadInputDiscretesRequest(0,4);
					var response=transaction(bridge,request,getParent().getUnitId());
					var values=new boolean[4];
					if(coils&&response instanceof ReadCoilsResponse r&&r.getCoils().size()>=4) for(int i=0;i<4;i++)values[i]=r.getCoilStatus(i);
					else if(!coils&&response instanceof ReadInputDiscretesResponse r&&r.getDiscretes().size()>=4)for(int i=0;i<4;i++)values[i]=r.getDiscreteStatus(i);
					else throw new OpenemsException("Invalid I/O read response");
					if(!active.getAsBoolean())return ExecuteState.NO_OP;runtime.read(epoch,coils,values);return ExecuteState.OK;
				}catch(Exception e){if(!active.getAsBoolean())return ExecuteState.NO_OP;runtime.testFailure(epoch,e);bridge.closeModbusConnection();runtime.failure(epoch,"I/O read failed: "+IoRuntime.safe(e));return new ExecuteState.Error(e);}
			 }
			}
		}
		@Override protected String payloadToString(ModbusRequest r){return "";}
		@Override protected String payloadToString(ModbusResponse r){return "";}
	}
	static final class IoWriteTask extends AbstractWriteTask<WriteCoilRequest,WriteCoilResponse> {
		private final IoRuntime runtime;private final long epoch;private final java.util.function.BooleanSupplier active;
		IoWriteTask(IoRuntime runtime,long epoch) {this(runtime,epoch,()->true);}
		IoWriteTask(IoRuntime runtime,long epoch,java.util.function.BooleanSupplier active) {super("LonhandWriteRelay",v->{},WriteCoilResponse.class,0,elements());this.runtime=runtime;this.epoch=epoch;this.active=active;}
		@Override public ExecuteState execute(AbstractModbusBridge bridge) {
			try {
			 synchronized(runtime) { synchronized(bridge) {
				if(!active.getAsBoolean()||!runtime.epoch(epoch))return ExecuteState.NO_OP;
				runtime.observeTransport(epoch,signature(bridge));
				if(!bridgeMatches(bridge,runtime.config()) || !Integer.valueOf(runtime.config().unitId()).equals(getParent().getUnitId())) {runtime.testFailure(epoch,new IllegalStateException("Active I/O bridge settings or unit address do not match saved configuration"));runtime.failure(epoch,"Selected PORT settings are unsupported or the driver is bound to the wrong PORT");return ExecuteState.NO_OP;}
				boolean sent=runtime.writeOne(epoch,(channel,value)->{
					runtime.validatePort();
					var response=transaction(bridge,new WriteCoilRequest(channel,value),getParent().getUnitId());
					if(!(response instanceof WriteCoilResponse r)||r.getReference()!=channel||r.getCoil()!=value)
						throw new OpenemsException("I/O relay write echo did not match");
				});
				return sent?ExecuteState.OK:ExecuteState.NO_OP;
			 }}
			}catch(Exception e){if(!active.getAsBoolean())return ExecuteState.NO_OP;bridge.closeModbusConnection();runtime.failure(epoch,"I/O write rejected: "+IoRuntime.safe(e));return new ExecuteState.Error(e);}
		}
		@Override protected String payloadToString(WriteCoilRequest r){return r.getReference()+":"+r.getCoil();}
	}
}
