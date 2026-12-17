package io.openems.edge.bms.service.alarms.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.Test;

import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.State;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Status;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Transition;

public class AlarmLifecycleStateMachineTest {

	@Test
	public void policyCoversAllStableAlarmBits() {
		var policy = AlarmLifecyclePolicy.defaults();
		assertEquals(3, AlarmLifecyclePolicy.VERSION);
		assertEquals(12, Alarm.values().length);
		assertEquals(12, policy.rules().size());
		for (var alarm : Alarm.values()) {
			assertEquals(alarm.ordinal(), alarm.bit());
			var rule = policy.rule(alarm);
			assertEquals(alarm == Alarm.SENSOR_MODULE_FAILURE ? 1 : 3, rule.raiseSamples());
			assertEquals(1, rule.clearSamples());
			assertEquals(0.0, rule.hysteresis(), 0.0);
			assertEquals(false, rule.latching());
		}
	}

	@Test
	public void nonLatchingAlarmDebouncesRaiseAndClearsOnFirstValidNormalObservation() {
		var rule = AlarmLifecyclePolicy.defaults().rule(Alarm.LOW_SOC);
		var state = State.inactive();
		state = apply(state, Observation.ACTIVE, rule).state();
		assertEquals(Status.PENDING_RAISE, state.status());
		state = apply(state, Observation.ACTIVE, rule).state();
		var raised = apply(state, Observation.ACTIVE, rule);
		assertEquals(Status.ACTIVE, raised.state().status());
		assertEquals(java.util.List.of(Transition.RAISED), raised.transitions());

		var suspended = apply(raised.state(), Observation.SUSPENDED, rule);
		assertEquals(raised.state(), suspended.state());
		var cleared = apply(suspended.state(), Observation.CLEAR, rule);
		assertEquals(Status.INACTIVE, cleared.state().status());
		assertEquals(java.util.List.of(Transition.CONDITION_CLEARED, Transition.CLEARED),
				cleared.transitions());
	}

	@Test
	public void defaultRuleAutomaticallyClearsWithoutAcknowledge() {
		var rule = AlarmLifecyclePolicy.defaults().rule(Alarm.CHARGE_OVERCURRENT);
		var state = State.inactive();
		for (int i = 0; i < rule.raiseSamples(); i++) state = apply(state, Observation.ACTIVE, rule).state();
		var cleared = apply(state, Observation.CLEAR, rule);
		assertEquals(Status.INACTIVE, cleared.state().status());
		assertEquals(java.util.List.of(Transition.CONDITION_CLEARED, Transition.CLEARED),
				cleared.transitions());
	}

	@Test
	public void legacyLatchedStateClosesUnderNonLatchingPolicy() {
		var rule = AlarmLifecyclePolicy.defaults().rule(Alarm.CHARGE_OVERCURRENT);
		var cleared = apply(new State(Status.LATCHED, 0, 0, false), Observation.CLEAR, rule);
		assertEquals(Status.INACTIVE, cleared.state().status());
		assertEquals(java.util.List.of(Transition.CLEARED), cleared.transitions());
	}

	@Test
	public void usesSharedClearCountAndNormalizesAlarmMarginsFromFelix() {
		var config = mock(AlarmConfig.class);
		when(config.pollSeconds()).thenReturn(1);
		when(config.clearSamples()).thenReturn(2);
		when(config.batteryVoltageHighClearHysteresisV()).thenReturn(2.0);
		when(config.lowCellVoltageClearHysteresisPct()).thenReturn(5.0);
		var policy = AlarmLifecyclePolicy.fromSettings(AlarmLifecyclePolicy.settings(config));
		assertEquals(2, policy.rule(Alarm.SENSOR_MODULE_FAILURE).clearSamples());
		assertEquals(2.0, policy.rule(Alarm.BATTERY_VOLTAGE_HIGH).hysteresis(), 0.0);
		assertEquals(0.05, policy.rule(Alarm.LOW_CELL_VOLTAGE).hysteresis(), 0.0);

		var rule = policy.rule(Alarm.BATTERY_VOLTAGE_HIGH);
		var active = new State(Status.ACTIVE, 0, 0, true);
		var firstClear = apply(active, Observation.CLEAR, rule);
		assertEquals(Status.PENDING_CLEAR, firstClear.state().status());
		assertEquals(Status.INACTIVE, apply(firstClear.state(), Observation.CLEAR, rule).state().status());

		when(config.lowCellVoltageClearHysteresisPct()).thenReturn(Double.NaN);
		assertThrows(IllegalArgumentException.class, () -> AlarmLifecyclePolicy.settings(config));
		when(config.lowCellVoltageClearHysteresisPct()).thenReturn(0.0);
		when(config.clearSamples()).thenReturn(0);
		assertThrows(IllegalArgumentException.class, () -> AlarmLifecyclePolicy.settings(config));
	}

	private static AlarmLifecycleStateMachine.Result apply(State state, Observation observation,
			AlarmLifecyclePolicy.Rule rule) {
		return AlarmLifecycleStateMachine.apply(state, observation, rule);
	}

}
