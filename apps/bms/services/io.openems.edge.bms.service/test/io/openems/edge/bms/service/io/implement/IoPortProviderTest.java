package io.openems.edge.bms.service.io.implement;

import static org.junit.Assert.*;
import java.util.*;
import org.junit.Test;

public class IoPortProviderTest {
	@Test public void threeOnboardPortsDefaultToPort3AndNoUsbAllowed()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {var p=f.service.ports();assertEquals("/dev/ttyS9",p.defaultPort());assertEquals(List.of("PORT1","PORT2","PORT3"),p.list("/dev/ttyS9").stream().map(x->x.displayName()).toList());assertThrows(IllegalArgumentException.class,()->p.selected("/dev/ttyUSB0"));}
	}
	@Test public void configuredBatteryReferenceOwnsPortEvenWhenDisabled()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {var c=f.create("BMS.Huasu.TA","ta");var v=new Hashtable<String,Object>();v.put("id","bmsHuasuTa-str1-cell1");v.put("enabled",false);v.put("modbusId","modbus2");c.update(v);var p=f.service.ports().list("/dev/ttyS9").get(2);assertFalse(p.available());assertTrue(p.reason().contains("bmsHuasuTa"));}
	}
	@Test public void ownIoDeviceBindingDoesNotConflictWithItsOwnLease()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {f.service.saveConnection(0,new io.openems.edge.bms.service.io.model.IoModuleModels.Connection(true,"/dev/ttyS9",254));f.service.ports().requireLease("/dev/ttyS9");assertTrue(f.service.ports().list("/dev/ttyS9").get(2).available());}
	}
	@Test public void freshConfigAdminWrappersDoNotMakeTheSelectedBaseItsOwnForeignOwner()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {
			org.mockito.Mockito.when(f.cm.listConfigurations(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> f.items.values().stream().map(item -> {
				var wrapper=org.mockito.Mockito.mock(org.osgi.service.cm.Configuration.class);
				org.mockito.Mockito.when(wrapper.getPid()).thenReturn(item.pid);
				org.mockito.Mockito.when(wrapper.getFactoryPid()).thenReturn(item.factory);
				org.mockito.Mockito.when(wrapper.getProperties()).thenAnswer(ignored -> item.props);
				return wrapper;
			}).toArray(org.osgi.service.cm.Configuration[]::new));
			var provider=f.service.ports();assertTrue(provider.list("/dev/ttyS9").get(2).available());provider.requireLease("/dev/ttyS9");
			f.items.get("modbus2").props.put("maxiems.modbusServerReservedBy","modbusServer0");
			assertFalse(provider.list("/dev/ttyS9").get(2).available());assertThrows(IllegalStateException.class,()->provider.requireLease("/dev/ttyS9"));
		}
	}
	@Test public void maintenanceAndIoClaimsRejectEachOtherAndReleaseByOwner()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {
			var claim=new Object();
			io.openems.edge.bms.service.serial.implement.SerialResourceGate.claimMaintenance(f.cm,"modbus2","/dev/ttyS9",claim);
			try {
				int updates=f.updates.get();assertThrows(IllegalStateException.class,()->f.service.saveConnection(0,new io.openems.edge.bms.service.io.model.IoModuleModels.Connection(true,"/dev/ttyS9",254)));assertEquals(updates,f.updates.get());
				io.openems.edge.bms.service.serial.implement.SerialResourceGate.releaseMaintenance("/dev/ttyS9",new Object());assertFalse(f.service.ports().list("/dev/ttyS9").get(2).available());
			}finally{io.openems.edge.bms.service.serial.implement.SerialResourceGate.releaseMaintenance("/dev/ttyS9",claim);}
			f.service.saveConnection(0,new io.openems.edge.bms.service.io.model.IoModuleModels.Connection(true,"/dev/ttyS9",254));
			assertThrows(IllegalStateException.class,()->io.openems.edge.bms.service.serial.implement.SerialResourceGate.claimMaintenance(f.cm,"modbus2","/dev/ttyS9",new Object()));
			var maintenance=new io.openems.edge.bms.service.maintenance.implement.BmsMaintenanceServiceImpl();
			var field=maintenance.getClass().getDeclaredField("configurationAdmin");field.setAccessible(true);field.set(maintenance,f.cm);
			var error=assertThrows(io.openems.common.exceptions.OpenemsException.class,()->maintenance.scanIr("modbus2",1,1,1));assertTrue(error.getMessage().contains("I/O mode"));
		}
	}
	@Test public void missingBaseIsReportedUnavailableWithoutFailingThePortList()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {f.items.remove("modbus0");var ports=f.service.ports().list("/dev/ttyS9");assertEquals(3,ports.size());assertFalse(ports.getFirst().available());assertTrue(ports.getFirst().reason().contains("existing Bridge.BmsModbus.Serial"));}
	}
	@Test public void foreignPhysicalOwnerAndServerReservationAreRejected()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {var c=f.create("Bridge.Modbus.Serial","foreign");var v=new Hashtable<String,Object>();v.put("id","foreign");v.put("portName","/dev/ttyS9");v.put("enabled",true);c.update(v);assertThrows(IllegalStateException.class,()->f.service.ports().requireLease("/dev/ttyS9"));c.delete();f.items.get("modbus2").props.put("maxiems.modbusServerReservedBy","modbusServer0");assertThrows(IllegalStateException.class,()->f.service.ports().requireLease("/dev/ttyS9"));}
	}
	@Test public void legacyEffectiveEnabledAllowsMigrationButNotWireLease()throws Exception {
		try(var f=new BmsIoModuleServiceImplTest.Fixture()) {var p=f.items.get("modbus2").props;p.put("enabled",false);p.put(IoPortProvider.RESERVED,"ioLonhand0");p.put(IoPortProvider.PREVIOUS_ENABLED,true);f.service.ports().requireAvailable("/dev/ttyS9",true);assertThrows(IllegalStateException.class,()->f.service.ports().requireLease("/dev/ttyS9"));}
	}
}
