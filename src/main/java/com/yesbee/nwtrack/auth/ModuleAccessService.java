package com.yesbee.nwtrack.auth;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import java.util.*;

/** Desktop module grants, checked from the database on every request. */
@Service
public class ModuleAccessService {
    private final JdbcTemplate jdbc;
    private final AccessPolicy access;
    public ModuleAccessService(JdbcTemplate jdbc,AccessPolicy access){this.jdbc=jdbc;this.access=access;}
    public List<Map<String,Object>> forUsername(String username){
        return access.modulesForUsername(username);
    }
    public boolean has(String key){return forUsername(access.token().getSubject()).stream().anyMatch(m->key.equals(m.get("key")));}
    public void requireAny(String... keys){
        access.session();
        if(Arrays.stream(keys).noneMatch(this::has))throw new AccessDeniedException("Missing module access: "+String.join(", ",keys));
    }
    public void authorize(String path,String method){
        access.session();
        if(!Set.of("/api/v1/auth/me","/api/v1/auth/change-password","/api/v1/auth/logout").contains(path)
            &&jdbc.queryForObject("select count(*) from users where id=? and initial_password_expires_at is not null",Integer.class,access.actor())>0)
            throw new AccessDeniedException("Change the initial password before using the application");
        if ("GET".equals(method) && "/api/v1/notifications".equals(path)) {
            access.require("READ");
            return; // Collection is always restricted to the authenticated recipient.
        }
        if ("GET".equals(method) && "/api/v1/stations".equals(path) && storageStationChoices()) {
            return;
        }
        if("PAD".equals(access.clientType())&&"STYLE_CONFIGURATOR".equals(access.role())){
            boolean tags=path.matches("/api/v1/nfc-tags(?:/[^/]+(?:/status)?)?")||path.matches("/api/v1/nfc-assignments(?:/[^/]+(?:/history)?)?");
            boolean assets=method.equals("GET")&&(path.matches("/api/v1/(?:trolleys|stations|processes|machines|storage-areas|storage-units|storage-locations)(?:/[^/]+)?")||path.matches("/api/v1/storage-areas/[^/]+/units"));
            if(tags||(assets&&!path.equals("/api/v1/trolleys/available"))){requireAny("tags");return;}
            boolean styles=method.equals("GET")&&(path.equals("/api/v1/styles")||path.matches("/api/v1/styles/[^/]+(?:/lots)?"));
            boolean lots=method.equals("GET")&&(path.equals("/api/v1/lots")||path.matches("/api/v1/lots/[^/]+"));
            boolean mapping=(Set.of("PUT","DELETE").contains(method)&&path.matches("/api/v1/lots/[^/]+/trolley"))
                ||(method.equals("POST")&&path.matches("/api/v1/lots/[^/]+/trolley-link"));
            boolean scan=method.equals("POST")&&path.equals("/api/v1/nfc/resolve");
            boolean available=method.equals("GET")&&path.equals("/api/v1/trolleys/available");
            if(scan){requireAny("lots","tags");return;}
            if(styles||lots||mapping||available){requireAny("lots");return;}
            if(Set.of("/api/v1/auth/me","/api/v1/auth/change-password","/api/v1/auth/logout","/api/v1/auth/refresh-tokens","/api/v1/auth/sessions","/api/v1/notifications").contains(path)
                ||path.matches("/api/v1/auth/sessions/[^/]+"))return;
            throw new AccessDeniedException("This endpoint is outside the Style Configurator PAD workflow");
        }
        if("PC".equals(access.clientType())&&lotManagementPath(path)){
            requireAny("lots");return;
        }
        if("PC".equals(access.clientType())&&"STYLE_CONFIGURATOR".equals(access.role())
            &&method.equals("POST")&&path.matches("/api/v1/styles/[^/]+/release")){
            requireAny("newstyle");return; // The resource interceptor enforces style ownership.
        }

        if(path.startsWith("/api/v1/styles")&&access.ownStylesOnly()
            &&!(method.equals("POST")&&path.equals("/api/v1/styles"))
            &&!(method.equals("PUT")&&path.matches("/api/v1/styles/[^/]+"))
            &&!(method.equals("GET")&&(path.equals("/api/v1/styles")||path.matches("/api/v1/styles/[^/]+(/derived-route)?"))))
            throw new AccessDeniedException("New Style grants create and view own styles only");
        if(!"PC".equals(access.clientType())){access.require(ApiAccessConfiguration.permission(path,method));return;}
        if(path.startsWith("/api/v1/auth/"))return;
        if(path.equals("/api/v1/ui/lookups")){requireAny("styles","newstyle","process","storage","users","trolleys","lots");return;}
        if(path.equals("/api/v1/access-roles/options")){requireAny("users","roles");return;}
        if(path.startsWith("/api/v1/access-roles")||path.equals("/api/v1/modules")){requireAny("roles");return;}
        if(path.startsWith("/api/v1/modules/"))return; // controller requires the specific module
        if(path.startsWith("/api/v1/users")){requireAny("users");return;}
        if(path.equals("/api/v1/trolleys/available")&&method.equals("GET")){requireAny("trolleys","lots");return;}
        if(path.startsWith("/api/v1/trolleys")){requireAny("trolleys");return;}
        if(path.startsWith("/api/v1/dashboard")||path.startsWith("/api/v1/displays")){requireAny("dashboard");return;}
        if(path.startsWith("/api/v1/reports")||path.endsWith("/progress")){requireAny("reports");return;}
        if(path.startsWith("/api/v1/nfc-tags")||path.startsWith("/api/v1/nfc-assignments")){requireAny("tags");return;}
        if(path.startsWith("/api/v1/processes")||path.startsWith("/api/v1/machines")){requireAny("process");return;}
        if(path.startsWith("/api/v1/storage-areas")||path.startsWith("/api/v1/storage-units")||path.startsWith("/api/v1/storage-locations")){requireAny("storage");return;}
        if(path.startsWith("/api/v1/styles")){
            boolean creator=access.role().equals("STYLE_CONFIGURATOR")||(!has("styles")&&has("newstyle"));
            if(creator){
                requireAny("newstyle");
                if(!(method.equals("POST")&&path.equals("/api/v1/styles"))
                    &&!(method.equals("PUT")&&path.matches("/api/v1/styles/[^/]+"))
                    &&!(method.equals("GET")&&(path.equals("/api/v1/styles")||path.matches("/api/v1/styles/[^/]+(/derived-route)?"))))
                    throw new AccessDeniedException("New Style grants create and view own styles only");
            }else requireAny("styles");
            return;
        }
        // Operational and unmodelled endpoints keep their PAD/action guards.
        // A module checkbox must not accidentally unlock operational APIs on PC.
        if(!Set.of("NW","ADMIN_IT").contains(access.role()))throw new AccessDeniedException("This endpoint is outside the granted desktop modules");
        access.require(ApiAccessConfiguration.permission(path,method));
    }
    public boolean storageStationChoices() {
        return Set.of("PC", "PAD").contains(access.clientType()) && has("storage");
    }

    public static boolean lotManagementPath(String path){
        return path.matches("/api/v1/lots(?:/[^/]+(?:/(?:timeline|cancel|trolley))?)?")
            ||path.matches("/api/v1/styles/[^/]+/lots");
    }
}
