package io.openems.edge.bms.service.io.implement;

import org.osgi.service.metatype.annotations.ObjectClassDefinition;
@ObjectClassDefinition(name="Lonhand LH-IO404-485")
@interface IoDeviceConfig {
	String id() default "ioLonhand0";
	String alias() default "Lonhand LH-IO404-485";
	boolean enabled() default false;
	String modbus_id() default "modbus2";
	int unitId() default 254;
	long configVersion() default 0;
}
