package io.openems.edge.bms.endpoints.monitoring;

import static org.junit.Assert.*;
import java.lang.reflect.*;
import java.util.*;
import org.junit.Test;
import com.google.gson.JsonObject;
import io.openems.common.jsonrpc.base.*;
import io.openems.edge.common.jsonapi.*;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.*;
import io.openems.edge.bms.service.monitoring.contracts.AlarmPolicyService;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;

public class AlarmPolicyJsonApiTest {
    @Test public void authenticationAndAdminRolePrecedeBusinessParsing()throws Exception {
        var malformed=new JsonObject();malformed.addProperty("token","invalid");malformed.addProperty("expectedVersion","malformed");
        assertTrue(invoke(api(null),AlarmPolicyJsonApi.SAVE,malformed).getAsJsonObject("error").get("message").getAsString().contains("session"));
        malformed.addProperty("token","valid");
        assertTrue(invoke(api(PlatformRole.BMS_VIEWER),AlarmPolicyJsonApi.SAVE,malformed).getAsJsonObject("error").get("message").getAsString().contains("role"));
    }
    @Test public void viewerCanReadDefaultsButCannotEdit()throws Exception {
        var p=new JsonObject();p.addProperty("token","valid");p.addProperty("stringKey","str1");
        var result=invoke(api(PlatformRole.BMS_VIEWER),AlarmPolicyJsonApi.GET,p).getAsJsonObject("result");
        assertFalse(result.get("editable").getAsBoolean());assertEquals(0,result.get("version").getAsLong());
        assertEquals(.1,result.getAsJsonObject("policy").get("highCellDeviationFraction").getAsDouble(),0);
    }
    @Test public void defaultSaveDoesNotRequireCustomFieldsAndReportsVersionConflicts()throws Exception {
        var p=new JsonObject();p.addProperty("token","valid");p.addProperty("stringKey","str1");p.addProperty("mode","DEFAULT");p.addProperty("expectedVersion",0);
        var result=invoke(api(PlatformRole.PLATFORM_ADMIN),AlarmPolicyJsonApi.SAVE,p).getAsJsonObject("result");assertEquals(1,result.get("version").getAsLong());
        p.addProperty("expectedVersion",3);assertTrue(invoke(api(PlatformRole.PLATFORM_ADMIN),AlarmPolicyJsonApi.SAVE,p).getAsJsonObject("error").get("message").getAsString().contains("VERSION_CONFLICT"));
    }
    @Test public void changeHistoryRequiresReadRoleAndSupportsLimit() throws Exception {
        var params = new JsonObject(); params.addProperty("token", "valid");
        assertTrue(invoke(api(null), AlarmPolicyJsonApi.LIST_CHANGES, params)
                .getAsJsonObject("error").get("message").getAsString().contains("session"));
        params.addProperty("stringKey", "str1"); params.addProperty("limit", 7);
        var report = invoke(api(PlatformRole.BMS_VIEWER), AlarmPolicyJsonApi.LIST_CHANGES, params).getAsJsonObject("result");
        assertEquals("str1", report.get("stringKey").getAsString());
        assertEquals(7, report.get("limit").getAsInt());
    }
    private static AlarmPolicyJsonApi api(PlatformRole role)throws Exception {
        var api=new AlarmPolicyJsonApi();
        var auth=(PlatformAuthenticationService)Proxy.newProxyInstance(PlatformAuthenticationService.class.getClassLoader(),new Class<?>[]{PlatformAuthenticationService.class},(proxy,method,args)-> {
            if(method.getName().equals("authenticateToken"))return role==null?Optional.empty():Optional.of(new AuthenticatedPrincipal(UUID.randomUUID(),"operator","Operator",Set.of(role)));
            return null;
        });
        var field=AlarmPolicyJsonApi.class.getDeclaredField("authentication");field.setAccessible(true);field.set(api,auth);
        var service=new AlarmPolicyService(){
            public JsonObject listChanges(String key, int limit) {
                var result = new JsonObject(); result.addProperty("stringKey", key); result.addProperty("limit", limit);
                return result;
            }
            public AlarmPolicy cached(String key){return AlarmPolicy.defaults(key);}
            public AlarmPolicy get(String key){return AlarmPolicy.defaults(key);}
            public AlarmPolicy save(String key,long version,AlarmPolicy.Mode mode,AlarmPolicy.Thresholds values,String actor){if(version!=0)throw new IllegalArgumentException("ALARM_POLICY_VERSION_CONFLICT");return new AlarmPolicy(key,1,mode,values,java.time.Instant.EPOCH,actor);}
        };
        field=AlarmPolicyJsonApi.class.getDeclaredField("policies");field.setAccessible(true);field.set(api,service);return api;
    }
    private static JsonObject invoke(JsonApi api,String method,JsonObject params)throws Exception {
        var builder=new JsonApiBuilder();api.buildJsonApiRoutes(builder);var call=new Call<JsonrpcRequest,JsonrpcResponse>(new GenericJsonrpcRequest(method,params));builder.handle(call);return call.getResponse().toJsonObject();
    }
}
