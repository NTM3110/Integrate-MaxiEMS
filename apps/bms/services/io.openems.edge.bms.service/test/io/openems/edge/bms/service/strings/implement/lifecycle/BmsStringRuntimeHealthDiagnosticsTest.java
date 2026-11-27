package io.openems.edge.bms.service.strings.implement.lifecycle;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import java.util.Map;
import java.util.UUID;
import org.junit.Test;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.bms.drivers.huasu.ta.BmsHuasuTa;
import io.openems.edge.bms.drivers.huasu.tc.BmsHuasuTc;
import io.openems.edge.bms.service.calculation.contracts.BmsStringCalculator;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

public class BmsStringRuntimeHealthDiagnosticsTest {
	@Test public void readyComponentsRemainReadyWithoutSensorDataOrLifecycleTrace() throws Exception {
		var fixture = new Fixture();
		var health = fixture.diagnostics.read(definition(1), 100_000);
		assertTrue(health.componentsReady()); assertEquals(1, health.readyTaComponentIndices().size());
		assertEquals(0, health.availableTaCount()); assertEquals("PENDING",health.tcDataState());
		when(fixture.calculator.latestSnapshot()).thenReturn(snapshot(100_000, BmsCalculationSnapshot.CellQuality.FRESH, BmsCalculationSnapshot.CurrentQuality.FRESH));
		health=fixture.diagnostics.read(definition(1),100_100);
		assertTrue(health.componentsReady());assertEquals(1,health.availableTaCount());assertEquals("AVAILABLE",health.tcDataState());
	}
	@Test public void retainedAndStalePhysicalValuesNeverCountAsAvailable() throws Exception {
		var f = new Fixture();
		when(f.calculator.latestSnapshot()).thenReturn(snapshot(100_000,BmsCalculationSnapshot.CellQuality.RETAINED,BmsCalculationSnapshot.CurrentQuality.RETAINED));
		var health=f.diagnostics.read(definition(1),100_100);
		assertTrue(health.componentsReady());assertEquals(0,health.availableTaCount());assertEquals("UNAVAILABLE",health.tcDataState());
		when(f.calculator.latestSnapshot()).thenReturn(snapshot(1,BmsCalculationSnapshot.CellQuality.FRESH,BmsCalculationSnapshot.CurrentQuality.FRESH));
		health=f.diagnostics.read(definition(1),100_100);
		assertTrue(health.componentsReady());assertEquals(0,health.availableTaCount());assertEquals("UNAVAILABLE",health.tcDataState());
	}
	@Test public void disabledOrMissingComponentsAreStartingEvenWithFreshSnapshot() throws Exception {
		var f=new Fixture();when(f.ta.isEnabled()).thenReturn(false);
		when(f.calculator.latestSnapshot()).thenReturn(snapshot(100_000,BmsCalculationSnapshot.CellQuality.FRESH,BmsCalculationSnapshot.CurrentQuality.FRESH));
		var health=f.diagnostics.read(definition(1),100_100);
		assertFalse(health.componentsReady());assertEquals(0,health.availableTaCount());assertTrue(health.tcComponentReady());
		assertFalse(f.diagnostics.read(definition(2),100_100).componentsReady());
		assertEquals(0,f.diagnostics.read(definition(2),100_100).availableTaCount());
		assertThrows(IllegalArgumentException.class,()->f.diagnostics.read(definition(0),100_100));
	}
	private static Definition definition(int count) { return new Definition(1,"str1",count,"brand","model",100d,2.5d,3.5d,3.6d,100d,200d,50d,2d,4d,"modbus0",1); }
	private static BmsCalculationSnapshot snapshot(long time,BmsCalculationSnapshot.CellQuality quality,BmsCalculationSnapshot.CurrentQuality current) {
		return new BmsCalculationSnapshot(UUID.randomUUID(),1,time,1,25d,1d,time,current,null,50d,90d,2.2d,2.2d,25d,100d,
			2.2d,1,2.1d,1,26d,1,24d,1,110,1,90,1,
			Map.of(1,new BmsCalculationSnapshot.Cell(1,2.2d,25d,100,50d,90d,0.001d,null,null,null,time,quality)),null);
	}
	private static class Fixture {
		final BmsStringRuntimeHealthDiagnostics diagnostics=new BmsStringRuntimeHealthDiagnostics();
		final BmsHuasuTa ta=mock(BmsHuasuTa.class);final BmsHuasuTc tc=mock(BmsHuasuTc.class);
		final BmsStringCalculator calculator=mock(BmsStringCalculator.class);
		Fixture() throws Exception {
			var manager=mock(ComponentManager.class);
			when(ta.isEnabled()).thenReturn(true);when(tc.isEnabled()).thenReturn(true);when(calculator.isEnabled()).thenReturn(true);
			when(manager.getComponent("bmsHuasuTa-str1-cell1")).thenReturn(ta);
			when(manager.getComponent("bmsHuasuTc-str1")).thenReturn(tc);
			when(manager.getComponent("ctrlBmsHuasuCalc-str1")).thenReturn(calculator);
			var field=BmsStringRuntimeHealthDiagnostics.class.getDeclaredField("componentManager");field.setAccessible(true);field.set(diagnostics,manager);
		}
	}
}
