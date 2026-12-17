package io.openems.edge.bms.controllers.iec104;

import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.DEFAULT_BIND_ADDRESS;
import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.DEFAULT_TCP_PORT;

import org.osgi.service.metatype.annotations.AttributeDefinition;
import org.osgi.service.metatype.annotations.ObjectClassDefinition;

@ObjectClassDefinition(name = "BMS IEC 104 Server", description = "Read-only IEC 104 TCP listener for BMS data.")
@interface Config {

	@AttributeDefinition(name = "Enabled")
	boolean enabled() default false;

	@AttributeDefinition(name = "Bind IP address")
	String bindAddress() default DEFAULT_BIND_ADDRESS;

	@AttributeDefinition(name = "TCP port", min = "1", max = "65535")
	int tcpPort() default DEFAULT_TCP_PORT;
}
