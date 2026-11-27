package io.openems.edge.bms.endpoints.io;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import java.util.UUID;
import org.junit.Test;
import com.google.gson.*;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.*;
import io.openems.edge.bms.service.io.contracts.BmsIoModuleService;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;

public class BmsIoModuleJsonApiTest {
	@Test public void authorizeBeforeCommandParsingAndReadOnlyViewerAllowed() throws Exception {
		var service=mock(BmsIoModuleService.class);var auth=mock(PlatformAuthenticationService.class);var api=api(service,auth);var p=new JsonObject();
		assertThrows(SecurityException.class,()->api.handle("save",p));p.addProperty("token","viewer");
		when(auth.authenticateToken("viewer")).thenReturn(Optional.of(principal(PlatformRole.BMS_VIEWER)));
		for(String action:List.of("save","setMode","setOutput","testConnection","saveConnection","saveControl","saveSerial"))assertThrows(SecurityException.class,()->api.handle(action,p));
		verifyZeroInteractions(service);when(service.get()).thenReturn(envelope());assertEquals(254,api.handle("get",p).getAsJsonObject("config").get("unitId").getAsInt());verify(service).get();
	}
	@Test public void strictManualFieldsAndFailureAreNotAcknowledged() throws Exception {
		var service=mock(BmsIoModuleService.class);var auth=mock(PlatformAuthenticationService.class);var api=api(service,auth);
		when(auth.authenticateToken("admin")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		var p=JsonParser.parseString("{\"token\":\"admin\",\"channel\":1,\"value\":true,\"expectedModeVersion\":3}").getAsJsonObject();
		when(service.setOutput(1,true,3)).thenReturn(envelope());var answer=api.handle("setOutput",p);assertTrue(answer.get("accepted").getAsBoolean());assertTrue(answer.getAsJsonObject("status").get("lastReadAt").isJsonNull());
		p.addProperty("value","true");assertThrows(IllegalArgumentException.class,()->api.handle("setOutput",p));
		p.addProperty("value",false);p.addProperty("channel",1.5);assertThrows(IllegalArgumentException.class,()->api.handle("setOutput",p));
		p.addProperty("channel",2);when(service.setOutput(2,false,3)).thenThrow(new IllegalStateException("Not in manual mode"));assertThrows(IllegalStateException.class,()->api.handle("setOutput",p));
	}
	@Test public void saveDefault254AndSelectedTypesArePassedTyped() throws Exception {
		var service=mock(BmsIoModuleService.class);var auth=mock(PlatformAuthenticationService.class);var api=api(service,auth);
		when(auth.authenticateToken("admin")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		var config=Config.defaults();var expected=config.withVersion(0);when(service.save(0,expected)).thenReturn(envelope());
		var p=new JsonObject();p.addProperty("token","admin");p.addProperty("expectedVersion",0);p.add("config",new GsonBuilder().serializeNulls().create().toJsonTree(config));
		assertEquals(254,api.handle("save",p).getAsJsonObject("config").get("unitId").getAsInt());verify(service).save(0,expected);
		p.getAsJsonObject("config").getAsJsonArray("slots").get(0).getAsJsonObject().getAsJsonArray("dataAlarmTypes").add("SENSOR_MODULE_FAILURE");
		assertThrows(IllegalArgumentException.class,()->api.handle("save",p));
	}
	@Test public void saveAcceptsAtomicModePairAndRejectsPartialPair() throws Exception {
		var service=mock(BmsIoModuleService.class);var auth=mock(PlatformAuthenticationService.class);var api=api(service,auth);
		when(auth.authenticateToken("admin")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		var p=new JsonObject();p.addProperty("token","admin");p.addProperty("expectedVersion",0);
		p.add("config",new GsonBuilder().serializeNulls().create().toJsonTree(Config.defaults()));p.addProperty("mode","AUTO");
		assertThrows(IllegalArgumentException.class,()->api.handle("save",p));verifyZeroInteractions(service);
		p.addProperty("expectedModeVersion",7);when(service.save(0,Config.defaults(),Mode.AUTO,7)).thenReturn(envelope());
		api.handle("save",p);verify(service).save(0,Config.defaults(),Mode.AUTO,7);
	}
	@Test public void connectionTestRequiresAdminAndStrictSavedVersion() throws Exception {
		var service=mock(BmsIoModuleService.class);var auth=mock(PlatformAuthenticationService.class);var api=api(service,auth);
		when(auth.authenticateToken("admin")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		var p=JsonParser.parseString("{\"token\":\"admin\",\"expectedVersion\":5}").getAsJsonObject();
		when(service.testConnection(5)).thenReturn(envelope());api.handle("testConnection",p);verify(service).testConnection(5);
		p.addProperty("expectedVersion",5.5);assertThrows(IllegalArgumentException.class,()->api.handle("testConnection",p));
	}
	@Test public void separateSaveCommandsUseTypedScopedInputs() throws Exception {
		var service=mock(BmsIoModuleService.class);var auth=mock(PlatformAuthenticationService.class);var api=api(service,auth);when(auth.authenticateToken("admin")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		var p=JsonParser.parseString("{\"token\":\"admin\",\"expectedVersion\":4,\"connection\":{\"enabled\":true,\"portName\":\"/dev/ttyS9\",\"unitId\":1}}").getAsJsonObject();
		when(service.saveConnection(4,new Connection(true,"/dev/ttyS9",1))).thenReturn(envelope());api.handle("saveConnection",p);verify(service).saveConnection(4,new Connection(true,"/dev/ttyS9",1));
		p=JsonParser.parseString("{\"token\":\"admin\",\"expectedVersion\":5,\"portId\":\"modbus2\",\"baudRate\":19200,\"dataBits\":8,\"parity\":\"EVEN\",\"stopBits\":\"TWO\"}").getAsJsonObject();
		var settings=new SerialSettings("modbus2",19200,8,"EVEN","TWO");when(service.saveSerial(5,settings)).thenReturn(envelope());api.handle("saveSerial",p);verify(service).saveSerial(5,settings);
		p.addProperty("dataBits",7);final var invalid=p;assertThrows(IllegalArgumentException.class,()->api.handle("saveSerial",invalid));
		p=JsonParser.parseString("{\"token\":\"admin\",\"expectedVersion\":6,\"mode\":\"MANUAL_TEST\",\"expectedModeVersion\":3,\"slots\":[{\"stringKey\":null,\"dataAlarmTypes\":[]},{\"stringKey\":null,\"dataAlarmTypes\":[]}]}").getAsJsonObject();
		var slots=List.of(new Slot(null,List.of()),new Slot(null,List.of()));when(service.saveControl(6,Mode.MANUAL_TEST,3,slots)).thenReturn(envelope());api.handle("saveControl",p);verify(service).saveControl(6,Mode.MANUAL_TEST,3,slots);
	}
	private static Envelope envelope(){return new Envelope(Config.defaults(),new Status(Mode.AUTO,0,"DISABLED",false,null,null,List.of(),List.of()),List.of(),List.of(),List.of());}
	private static AuthenticatedPrincipal principal(PlatformRole role){return new AuthenticatedPrincipal(UUID.randomUUID(),"test","Test",Set.of(role));}
	private static BmsIoModuleJsonApi api(BmsIoModuleService service,PlatformAuthenticationService auth)throws Exception {var a=new BmsIoModuleJsonApi();inject(a,"service",service);inject(a,"authentication",auth);return a;}
	private static void inject(Object o,String name,Object value)throws Exception{var f=o.getClass().getDeclaredField(name);f.setAccessible(true);f.set(o,value);}
}
