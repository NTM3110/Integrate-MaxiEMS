package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** JDBC mechanics for fixed, reviewed domain columns. Never an EAV/key-value schema. */
final class CalibrationTypedFields {
	enum Kind { NUMERIC, INTEGER, BIGINT, BOOLEAN, TEXT, UUID, EPOCH }
	record Field(String name,String column,Kind kind) {
		String definition() { return this.column+" "+switch(this.kind) {
			case TEXT -> "TEXT"; case EPOCH -> "TIMESTAMPTZ"; default -> this.kind.name();
		}; }
		String json(String alias) {
			var column=alias+"."+this.column;
			return "'"+this.name+"',"+(this.kind==Kind.EPOCH?"(extract(epoch from "+column+")*1000)::bigint":column);
		}
	}
	private CalibrationTypedFields() { }

	static String definitions(Field[] fields) { return Arrays.stream(fields).map(Field::definition).collect(Collectors.joining(",")); }
	static String projection(Field[] fields,String alias) { return "jsonb_build_object("+Arrays.stream(fields).map(field->field.json(alias)).collect(Collectors.joining(","))+")"; }

	static void validate(JsonObject value,Field[] fields,Set<String> structures) throws SQLException {
		var allowed=Arrays.stream(fields).map(Field::name).collect(Collectors.toSet());allowed.addAll(structures);
		for (var key:value.keySet()) if (!allowed.contains(key)) throw new SQLException("Unmapped calibration field: "+key,"22023");
		for (var field:fields) {
			var item=value.get(field.name);
			if (item==null || item.isJsonNull()) continue;
			if (!item.isJsonPrimitive()) throw new SQLException("Invalid calibration field type: "+field.name,"22023");
			var primitive=item.getAsJsonPrimitive();
			boolean valid=switch(field.kind) {
			case BOOLEAN -> primitive.isBoolean();
			case TEXT, UUID -> primitive.isString();
			default -> primitive.isNumber();
			};
			if (!valid) throw new SQLException("Invalid calibration field type: "+field.name,"22023");
			if (primitive.isNumber() && !Double.isFinite(item.getAsDouble())) throw new SQLException("Non-finite calibration field: "+field.name,"22023");
		}
	}

	static void replace(Connection connection,String table,long runtimeId,JsonElement value,Field[] fields,Set<String> structures) throws SQLException {
		if (value!=null && !value.isJsonNull() && !value.isJsonObject()) throw new SQLException("Expected typed calibration object","22023");
		var object=value==null || value.isJsonNull()?null:value.getAsJsonObject();
		if (object!=null) validate(object,fields,structures);
		try (var delete=connection.prepareStatement("DELETE FROM bms."+table+" WHERE runtime_id=?")) { delete.setLong(1,runtimeId);delete.executeUpdate(); }
		if (object==null) return;
		var columns=Arrays.stream(fields).map(Field::column).collect(Collectors.joining(","));
		var parameters=Arrays.stream(fields).map(field->"?").collect(Collectors.joining(","));
		try (var insert=connection.prepareStatement("INSERT INTO bms."+table+"(runtime_id,"+columns+") VALUES(?,"+parameters+")")) {
			insert.setLong(1,runtimeId);
			for (var index=0;index<fields.length;index++) bind(insert,index+2,object.get(fields[index].name),fields[index].kind);
			insert.executeUpdate();
		}
	}

	static void bind(java.sql.PreparedStatement statement,int parameter,JsonElement value,Kind kind) throws SQLException {
		if (value==null || value.isJsonNull()) { statement.setNull(parameter,switch(kind) {
		case TEXT -> Types.VARCHAR;case UUID -> Types.OTHER;case EPOCH -> Types.TIMESTAMP_WITH_TIMEZONE;case BOOLEAN -> Types.BOOLEAN;default -> Types.NUMERIC;
		});return; }
		switch(kind) {
		case NUMERIC -> statement.setBigDecimal(parameter,value.getAsBigDecimal());
		case INTEGER -> statement.setInt(parameter,value.getAsBigDecimal().intValueExact());
		case BIGINT -> statement.setLong(parameter,value.getAsBigDecimal().longValueExact());
		case BOOLEAN -> statement.setBoolean(parameter,value.getAsBoolean());
		case TEXT -> statement.setString(parameter,value.getAsString());
		case UUID -> statement.setObject(parameter,UUID.fromString(value.getAsString()));
		case EPOCH -> statement.setTimestamp(parameter,Timestamp.from(Instant.ofEpochMilli(value.getAsBigDecimal().longValueExact())));
		}
	}
}
