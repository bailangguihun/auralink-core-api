package com.auralink.catalogadmin;

import static com.auralink.catalogadmin.CatalogAdminError.conflict;
import static com.auralink.catalogadmin.CatalogAdminError.forbidden;
import static com.auralink.catalogadmin.CatalogAdminError.invalid;
import static com.auralink.catalogadmin.CatalogAdminError.missing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name = "auralink.catalog-admin.enabled", havingValue = "true")
class CatalogAdminAccounts {
   static final String ADMIN = "ROLE_ADMIN";
   private static final String USER = "ROLE_USER";
   private static final String USABLE = """
       enabled AND account_non_expired AND account_non_locked AND credentials_non_expired
       """;
   private static final String ACCOUNT = """
       SELECT id, username, email, role, enabled,
              account_non_expired AND account_non_locked AND credentials_non_expired AS available
         FROM catalog_users
       """;

   record Account(long id, String username, String email, String role, boolean enabled, boolean available) {}
   record Audit(long id, String actor, String action, String target, String detail, String createdAt) {}
   record AccountPage(List<Account> items, boolean hasNext) {}

   final NamedParameterJdbcTemplate jdbc;
   private final TransactionTemplate transaction;
   private final ObjectMapper json;

   CatalogAdminAccounts(@Qualifier("catalogAuthJdbcTemplate") NamedParameterJdbcTemplate jdbc,
                        @Qualifier("catalogAuthTransactionManager") PlatformTransactionManager transaction,
                        ObjectMapper json) {
      this.jdbc = jdbc;
      this.transaction = new TransactionTemplate(transaction);
      this.transaction.setTimeout(20);
      this.json = json;
   }

   Account requireAdministrator(Authentication actor) {
      return requireAdministrator(actor, false);
   }

   private Account requireAdministrator(Authentication actor, boolean lock) {
      if (actor == null || actor.getAuthorities().stream().noneMatch(authority -> ADMIN.equals(authority.getAuthority()))) {
         throw forbidden();
      }
      return jdbc.query(ACCOUNT + " WHERE username = :name AND role = 'ROLE_ADMIN' AND " + USABLE
            + (lock ? " FOR SHARE" : ""), Map.of("name", actor.getName()), CatalogAdminAccounts::account)
         .stream().findFirst().orElseThrow(CatalogAdminError::forbidden);
   }

   <T> T write(Authentication actor, java.util.function.Function<Account, T> action) {
      return transaction.execute(status -> action.apply(requireAdministrator(actor, true)));
   }

   AccountPage search(Authentication actor, String query, int page) {
      requireAdministrator(actor);
      if (query.length() > 100 || page < 0 || page > 10000) throw invalid("搜索条件无效。");
      var matches = jdbc.query(ACCOUNT + """
          WHERE :query = '' OR position(lower(:query) in lower(username)) > 0
             OR position(lower(:query) in lower(email)) > 0
          ORDER BY id DESC LIMIT 26 OFFSET :offset
          """, Map.of("query", query.strip(), "offset", page * 25), CatalogAdminAccounts::account);
      return new AccountPage(matches.stream().limit(25).toList(), matches.size() > 25);
   }

   Account change(Authentication actor, long id, String role, Boolean enabled) {
      if ((role == null) == (enabled == null) || (role != null && !List.of(ADMIN, USER).contains(role))) {
         throw invalid("请选择授予权限、撤销权限、禁止或恢复登录。");
      }
      return transaction.execute(status -> {
         // Serialize all role and enabled changes before taking the actor and target row locks.
         jdbc.getJdbcTemplate().execute("SELECT pg_advisory_xact_lock(187581731, 1)");
         Account operator = requireAdministrator(actor, true);
         Account before = jdbc.query(ACCOUNT + " WHERE id = :id FOR UPDATE", Map.of("id", id), CatalogAdminAccounts::account)
            .stream().findFirst().orElseThrow(() -> missing("账号不存在。"));
         String nextRole = role == null ? before.role() : role;
         boolean nextEnabled = enabled == null ? before.enabled() : enabled;
         if (before.role().equals(nextRole) && before.enabled() == nextEnabled) return before;
         if (ADMIN.equals(before.role()) && before.enabled() && before.available()
               && (!ADMIN.equals(nextRole) || !nextEnabled)
               && jdbc.getJdbcTemplate().queryForObject(
                  "SELECT count(*) FROM catalog_users WHERE role = 'ROLE_ADMIN' AND " + USABLE, Long.class) <= 1) {
            throw conflict("请先确保有另一名可用管理员。");
         }
         jdbc.update("""
             UPDATE catalog_users SET role = :role, enabled = :enabled, updated_at = (clock_timestamp() AT TIME ZONE 'UTC')
              WHERE id = :id
             """, Map.of("role", nextRole, "enabled", nextEnabled, "id", id));
         audit(operator, role != null ? (ADMIN.equals(nextRole) ? "GRANT_ADMIN" : "REVOKE_ADMIN")
               : (nextEnabled ? "ENABLE_LOGIN" : "DISABLE_LOGIN"), String.valueOf(id),
            Map.of("username", before.username(), "previousRole", before.role(), "role", nextRole,
               "previousEnabled", before.enabled(), "enabled", nextEnabled));
         return new Account(id, before.username(), before.email(), nextRole, nextEnabled, before.available());
      });
   }

   List<Audit> history(Authentication actor, long before) {
      requireAdministrator(actor);
      if (before < 1) throw invalid("无效的记录游标。");
      return jdbc.query("""
          SELECT id, actor_username, action, target, detail::text, created_at
            FROM catalog_admin_audit WHERE id < :before ORDER BY id DESC LIMIT 30
          """, Map.of("before", before), (row, index) -> new Audit(row.getLong("id"), row.getString("actor_username"),
         row.getString("action"), row.getString("target"), row.getString("detail"), row.getObject("created_at", OffsetDateTime.class).toInstant().toString()));
   }

   void audit(Account actor, String action, String target, Object detail) {
      jdbc.update("""
          INSERT INTO catalog_admin_audit(actor_id, actor_username, action, target, detail)
          VALUES (:id, :actor, :action, :target, CAST(:detail AS jsonb))
          """, Map.of("id", actor.id(), "actor", actor.username(), "action", action, "target", target, "detail", encode(detail)));
   }

   String encode(Object value) {
      try {
         return json.writeValueAsString(value);
      } catch (JsonProcessingException error) {
         throw new IllegalStateException("Could not serialize catalog admin data", error);
      }
   }

   <T> T decode(String value, Class<T> type) {
      try {
         return json.readValue(value, type);
      } catch (JsonProcessingException error) {
         throw new IllegalStateException("Invalid stored catalog admin data", error);
      }
   }

   private static Account account(ResultSet row, int index) throws SQLException {
      return new Account(row.getLong("id"), row.getString("username"), row.getString("email"),
         row.getString("role"), row.getBoolean("enabled"), row.getBoolean("available"));
   }
}
