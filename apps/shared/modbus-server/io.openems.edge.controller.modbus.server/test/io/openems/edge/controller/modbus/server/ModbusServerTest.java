package io.openems.edge.controller.modbus.server;

import static org.junit.Assert.assertArrayEquals;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HexFormat;

import org.junit.Test;

import com.ghgande.j2mod.modbus.procimg.SimpleInputRegister;
import com.ghgande.j2mod.modbus.procimg.SimpleProcessImage;

public class ModbusServerTest {
	@Test
	public void servesRegistersSuppliedByAnApplication() throws Exception {
		var address = InetAddress.getLoopbackAddress();
		int port;
		try (var reserved = new ServerSocket(0, 1, address)) {
			port = reserved.getLocalPort();
		}
		var image = new SimpleProcessImage(7);
		image.addInputRegister(new SimpleInputRegister(0x1234));
		var hex = HexFormat.of();
		try (var server = new ModbusServer(image)) {
			server.startTcp(address, port, 7);
			try (var master = new Socket(address, port)) {
				master.setSoTimeout(3000);
				// Transaction 1, unit 7, FC4, address 0, one input register.
				master.getOutputStream().write(hex.parseHex("000100000006070400000001"));
				var expected = hex.parseHex("0001000000050704021234");
				assertArrayEquals(expected, master.getInputStream().readNBytes(expected.length));
			}
		}
	}
}
