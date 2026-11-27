package io.openems.edge.meter.iec104.test;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(name = "Meter IEC 104 Data",
		description = "Reads 19 short floating point measurements from an IEC 104 station.")
@interface Iec104DataConfig {

	@AttributeDefinition(name = "Component-ID")
	String id() default "iec104-data0";

	@AttributeDefinition(name = "Alias")
	String alias() default "";

	@AttributeDefinition(name = "Is enabled")
	boolean enabled() default true;

	@AttributeDefinition(name = "ASDU Common Address",
			description = "Station address shown in the ASDU column of your IEC 104 client.", min = "1", max = "65534")
	int commonAddress() default 1;

	@AttributeDefinition(name = "IEC 104 Bridge-ID")
	String bridge_id() default "iec1040";

	String webconsole_configurationFactory_nameHint() default "Meter IEC 104 Data [{id}]";
}
