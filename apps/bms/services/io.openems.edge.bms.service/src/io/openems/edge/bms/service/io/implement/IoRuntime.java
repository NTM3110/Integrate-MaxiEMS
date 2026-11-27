package io.openems.edge.bms.service.io.implement;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;

/** One gate covers actual wire transactions and mode/config ACKs. No queued write crosses an ACK. */
final class IoRuntime {
	@FunctionalInterface interface PortValidator { void validate(Config config) throws Exception; }
	private PortValidator portValidator=c->{};
	synchronized void portValidator(PortValidator validator) {this.portValidator=java.util.Objects.requireNonNull(validator);}
	synchronized void validatePort() throws Exception {portValidator.validate(config);}
	@FunctionalInterface interface WireWrite { void send(int channel, boolean value) throws Exception; }
	private Config config = Config.defaults();
	private long transportVersion;
	private String transportSignature;
	private Mode mode = Mode.AUTO;
	private long modeVersion;
	private final Boolean[] actual = new Boolean[4], inputs = new Boolean[4], desired = new Boolean[4];
	private final boolean[] pending = new boolean[4], confirmed = new boolean[4], awaitingReadback = new boolean[4];
	private final String[] sourceState = {"UNKNOWN","UNKNOWN","UNKNOWN","UNKNOWN"};
	private final List<List<String>> activeAlarms = new ArrayList<>(List.of(List.of(),List.of(),List.of(),List.of()));
	private Instant coilsAt, inputsAt;
	private String error, sourceError;
	private boolean sourceReady;
	private boolean paused;
	private ConnectionTest connectionTest;
	private boolean testedCoils,testedInputs;
	private long testDeadline;
	private final java.util.function.LongSupplier nanoTime;
	IoRuntime() {this(System::nanoTime);}
	IoRuntime(java.util.function.LongSupplier nanoTime) {this.nanoTime=nanoTime;}
	synchronized void beginConnectionTest(long expectedVersion) {
		expireConnectionTest();
		if(expectedVersion!=config.version())throw new IllegalStateException("I/O configuration has changed; refresh and try again");
		if(!config.enabled()||paused)throw new IllegalStateException("Enable and save the I/O module before testing");
		if(testRunning())throw new IllegalStateException("An I/O connection test is already running");
		String now=Instant.now().toString();
		connectionTest=new ConnectionTest(java.util.UUID.randomUUID().toString(),expectedVersion,"RUNNING",now,null,List.of());
		testedCoils=false;testedInputs=false;testDeadline=nanoTime.getAsLong()+java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
		testLog("CONFIG","Saved configuration: "+config.portName()+", unit "+config.unitId()+", "+config.baudRate()+" baud, "+config.dataBits()+"/"+config.parity()+"/"+config.stopBits());
	}
	private boolean testRunning() {return connectionTest!=null&&"RUNNING".equals(connectionTest.status());}
	synchronized void testLog(String step,String message) {
		if(!testRunning())return;
		var log=new ArrayList<>(connectionTest.log());
		if(log.size()<20)log.add(new ConnectionTestEntry(Instant.now().toString(),step,message));
		connectionTest=new ConnectionTest(connectionTest.runId(),connectionTest.configVersion(),connectionTest.status(),connectionTest.startedAt(),connectionTest.finishedAt(),List.copyOf(log));
	}
	private void finishTest(String status,String step,String message) {
		if(!testRunning())return;
		var log=new ArrayList<>(connectionTest.log());
		if(log.size()>=20)log.remove(log.size()-1);
		log.add(new ConnectionTestEntry(Instant.now().toString(),step,message));
		connectionTest=new ConnectionTest(connectionTest.runId(),connectionTest.configVersion(),status,connectionTest.startedAt(),Instant.now().toString(),List.copyOf(log));
	}
	synchronized void expireConnectionTest() {
		if(testRunning()&&nanoTime.getAsLong()-testDeadline>=0)finishTest("FAILED","TIMEOUT","No complete fresh FC01/FC02 read within 10 seconds. Check that the I/O driver and its serial worker are active.");
	}
	synchronized void testFailure(long epoch,Exception error) {
		if(testRunning()&&epoch(epoch)&&connectionTest.configVersion()==config.version())finishTest("FAILED","ERROR",diagnostic(error));
	}
	static String diagnostic(Exception error) {
		var out=new StringBuilder();Throwable cause=error;
		for(int i=0;i<4&&cause!=null;i++,cause=cause.getCause()) {
			if(i>0)out.append("; caused by ");out.append(cause.getClass().getSimpleName()).append(": ").append(cause.getMessage()==null?"No additional detail":cause.getMessage());
		}
		String value=out.toString().replaceAll("[\\r\\n\\p{Cntrl}]"," ").replaceAll("(?i)(password|token|secret|authorization)([ \t]*[:=][ \t]*)[^ ,;]+","$1$2<REDACTED>");
		return value.substring(0,Math.min(900,value.length()));
	}

	synchronized void configure(Config value) {configure(value,value.version());}
	synchronized void configure(Config value,long transportVersion) {
		this.transportVersion=transportVersion;this.transportSignature=null;
		finishTest("FAILED","CANCELLED","Configuration changed; start a new connection test.");
		this.config = value; this.mode = Mode.AUTO; this.modeVersion++;
		Arrays.fill(this.actual,null); Arrays.fill(this.inputs,null); Arrays.fill(this.desired,null);
		Arrays.fill(this.pending,false); Arrays.fill(this.awaitingReadback,false); Arrays.fill(this.confirmed,false); Arrays.fill(this.sourceState,"UNKNOWN");
		this.coilsAt=null; this.inputsAt=null; this.sourceReady=false; this.error=null; this.sourceError=null; this.paused=false;
	}
	synchronized void stage(Config value) {var previousMode=mode;configure(value);mode=previousMode;paused=true;}
	synchronized void commit(long version) {if(config.version()!=version)throw new IllegalStateException("I/O configuration changed");paused=false;}
	synchronized void rollback(Config value,Mode previousMode) {rollback(value,previousMode,value.version());}
	synchronized void rollback(Config value,Mode previousMode,long transportVersion) {configure(value,transportVersion);mode=previousMode;paused=true;}
	synchronized void suspend(String message) {paused=true;sourceReady=false;error=message;Arrays.fill(actual,null);Arrays.fill(inputs,null);Arrays.fill(pending,false);Arrays.fill(awaitingReadback,false);Arrays.fill(confirmed,false);}
	synchronized Config config() { return this.config; }
	synchronized void observeTransport(long epoch,String signature) {
		if(!epoch(epoch))return;
		if(transportSignature==null){transportSignature=signature;return;}
		if(transportSignature.equals(signature))return;
		transportSignature=signature;modeVersion++;
		Arrays.fill(actual,null);Arrays.fill(inputs,null);Arrays.fill(desired,null);Arrays.fill(pending,false);Arrays.fill(awaitingReadback,false);Arrays.fill(confirmed,false);
		coilsAt=null;inputsAt=null;error=null;
		finishTest("FAILED","SERIAL_CHANGED","Selected PORT serial settings changed; a new fresh-read test is required.");
	}
	synchronized long transportVersion() {return transportVersion;}
	synchronized void mapping(Config next,Mode nextMode) {
		finishTest("FAILED","CANCELLED","Configuration changed; start a new connection test.");
		config=next;mode=nextMode;modeVersion++;
		Arrays.fill(desired,null);Arrays.fill(pending,false);Arrays.fill(awaitingReadback,false);Arrays.fill(confirmed,false);
		Arrays.fill(sourceState,"UNKNOWN");sourceReady=false;sourceError=null;
	}
	synchronized void requireModeVersion(long expected) {if(expected!=modeVersion)throw new IllegalStateException("I/O mode has changed; refresh and try again");}
	synchronized boolean epoch(long epoch) { return config.enabled() && !paused && transportVersion==epoch; }
	synchronized void mode(Mode value,long expected) {
		if (value==null || expected!=modeVersion) throw new IllegalStateException("I/O mode has changed; refresh and try again");
		if (!config.enabled() || paused) throw new IllegalStateException("I/O module is disabled or being configured");
		if (mode==value) return;
		mode=value; modeVersion++; Arrays.fill(pending,false); Arrays.fill(awaitingReadback,false); Arrays.fill(desired,null); Arrays.fill(confirmed,false);
	}
	synchronized void manual(int channel,boolean value,long expected) {
		if (channel<1 || channel>4) throw new IllegalArgumentException("Output must be between 1 and 4");
		if (paused || mode!=Mode.MANUAL_TEST || expected!=modeVersion) throw new IllegalStateException("Manual test mode has changed");
		if (!config.enabled() || !online()) throw new IllegalStateException("I/O module is not connected");
		int i=channel-1;
		if (pending[i] || awaitingReadback[i]) throw new IllegalStateException("This relay command is still pending");
		desired[i]=value; pending[i]=true; confirmed[i]=false;
	}
	synchronized void sources(long epoch,Boolean[] targets,String[] states,List<List<String>> alarms,boolean ready,String sourceError) {
		if (!config.enabled()||paused||config.version()!=epoch) return;
		this.sourceReady=ready;
		this.sourceError=sourceError;
		for (int i=0;i<4;i++) {
			sourceState[i]=states[i]; activeAlarms.set(i,List.copyOf(alarms.get(i)));
			if (mode==Mode.AUTO) {
				if (!java.util.Objects.equals(desired[i],targets[i])) {confirmed[i]=false;awaitingReadback[i]=false;}
				desired[i]=targets[i];
				pending[i]=targets[i]!=null && online() && !targets[i].equals(actual[i]) && !awaitingReadback[i];
			}
		}
	}
	/** Called only by the bridge worker. Intent is consumed before send, never replayed after ambiguous failure. */
	synchronized boolean writeOne(long epoch, WireWrite wire) throws Exception {
		if (!epoch(epoch)) return false;
		if (!online()) {Arrays.fill(pending,false);Arrays.fill(awaitingReadback,false);return false;}
		for (int i=0;i<4;i++) if (pending[i] && desired[i]!=null) {
			boolean target=desired[i]; pending[i]=false; confirmed[i]=false;
			try { wire.send(i,target); awaitingReadback[i]=true; actual[i]=null; }
			catch (Exception e) { failure(epoch,"Relay write failed: "+safe(e)); throw e; }
			return true;
		}
		return false;
	}
	synchronized void read(long epoch,boolean coils,boolean[] values) {
		if (!epoch(epoch) || values.length!=4) return;
		for (int i=0;i<4;i++) {
			if (coils) { actual[i]=values[i]; awaitingReadback[i]=false; confirmed[i]=desired[i]!=null && desired[i].equals(actual[i]) && !pending[i]; }
			else inputs[i]=values[i];
		}
		if (coils) coilsAt=Instant.now(); else inputsAt=Instant.now();
		expireConnectionTest();
		if(testRunning()&&connectionTest.configVersion()==config.version()) {
			if(coils&&!testedCoils) {testedCoils=true;testLog("FC01","Received relay states for all four outputs.");}
			if(!coils&&!testedInputs) {testedInputs=true;testLog("FC02","Received input states for all four inputs.");}
			if(testedCoils&&testedInputs)finishTest("PASSED","COMPLETE","Fresh FC01 and FC02 responses confirmed. No relay write was requested by this test.");
		}
		if (online()) error=null;
	}
	synchronized void failure(long epoch,String message) {
		if (!epoch(epoch)) return;
		this.error=message; this.coilsAt=null; this.inputsAt=null;
		Arrays.fill(actual,null); Arrays.fill(inputs,null); Arrays.fill(confirmed,false); Arrays.fill(pending,false); Arrays.fill(awaitingReadback,false);
	}
	private boolean online() { var threshold=Instant.now().minusSeconds(10); return coilsAt!=null && inputsAt!=null
			&& !coilsAt.isBefore(threshold) && !inputsAt.isBefore(threshold); }
	synchronized Status status() {
		expireConnectionTest();
		boolean connected=online(); var in=new ArrayList<Input>(); var out=new ArrayList<Output>();
		for (int i=0;i<4;i++) {
			in.add(new Input(i+1,connected?inputs[i]:null));
			out.add(new Output(i+1,config.slots().get(i/2).stringKey(),i%2==0?"DATA_ALARM":"SENSOR_MODULE_FAILURE",
					connected?actual[i]:null,desired[i],connected&&confirmed[i],pending[i]||awaitingReadback[i],sourceState[i],activeAlarms.get(i)));
		}
		String connection=!config.enabled()?"DISABLED":connected?"ONLINE":error==null?"CONNECTING":"OFFLINE";
		return new Status(mode,modeVersion,connection,sourceReady,coilsAt==null?null:coilsAt.toString(),error!=null?error:sourceError,List.copyOf(in),List.copyOf(out),connectionTest);
	}
	static String safe(Exception e) { String s=e.getMessage(); return (s==null?e.getClass().getSimpleName():s).replaceAll("[\r\n]"," ").substring(0,Math.min(300,(s==null?e.getClass().getSimpleName():s).length())); }
}
