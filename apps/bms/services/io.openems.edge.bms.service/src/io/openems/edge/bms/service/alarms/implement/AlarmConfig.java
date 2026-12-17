package io.openems.edge.bms.service.alarms.implement;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(name = "MaxiEMS BMS Monitoring Alarm Processor",
		description = "Processes atomic monitoring frames outside the OpenEMS scheduler cycle")
@interface AlarmConfig {
	String PID = "Bms.Monitoring.Alarms";

	@AttributeDefinition(name = "Enabled")
	boolean enabled() default true;

	@AttributeDefinition(name = "Provider poll interval (seconds)", min = "1")
	int pollSeconds() default 1;

	@AttributeDefinition(name = "Clear samples", min = "1",
			description = "Number of valid normal samples required to clear any alarm")
	int clearSamples() default 1;

	@AttributeDefinition(name = "Low cell voltage recovery margin (% of threshold)", min = "0")
	double lowCellVoltageClearHysteresisPct() default 0;

	@AttributeDefinition(name = "High cell voltage recovery margin (% of threshold)", min = "0")
	double highCellVoltageClearHysteresisPct() default 0;

	@AttributeDefinition(name = "Low battery voltage recovery margin (V)", min = "0")
	double batteryVoltageLowClearHysteresisV() default 0;

	@AttributeDefinition(name = "High battery voltage recovery margin (V)", min = "0")
	double batteryVoltageHighClearHysteresisV() default 0;

	@AttributeDefinition(name = "Cell resistance recovery margin (% of threshold)", min = "0")
	double cellResistanceClearHysteresisPct() default 0;

	@AttributeDefinition(name = "Cell temperature recovery margin (°C)", min = "0")
	double cellTemperatureClearHysteresisC() default 0;

	@AttributeDefinition(name = "Float charge overcurrent recovery margin (% of threshold)", min = "0")
	double floatChargeOvercurrentClearHysteresisPct() default 0;

	@AttributeDefinition(name = "Charge overcurrent recovery margin (% of threshold)", min = "0")
	double chargeOvercurrentClearHysteresisPct() default 0;

	@AttributeDefinition(name = "Low SoC recovery margin (percentage points)", min = "0")
	double lowSocClearHysteresisPercentagePoints() default 0;

	@AttributeDefinition(name = "High ambient temperature recovery margin (°C)", min = "0")
	double highAmbientTemperatureClearHysteresisC() default 0;

	@AttributeDefinition(name = "Midpoint voltage recovery margin (V)", min = "0")
	double midpointVoltageClearHysteresisV() default 0;

	@AttributeDefinition(name = "Monitoring alarm debug logging",
			description = "Write rate-limited alarm evaluations and input quality to the backend journal")
	boolean debugLoggingEnabled() default false;
}
