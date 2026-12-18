/*
 * Copyright (c) 2024 Kingsrook, LLC
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * Copyright 2024 Kingsrook, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.kingsrook.qbits.sessionstore.providers;


import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import com.kingsrook.qbits.sessionstore.QSessionStoreProviderFactory;
import com.kingsrook.qbits.sessionstore.QSessionStoreProviderInterface;
import com.kingsrook.qbits.sessionstore.QSessionStoreProviderType;
import com.kingsrook.qbits.sessionstore.QSessionStoreQBitConfig;
import com.kingsrook.qbits.sessionstore.QSessionStoreQBitProducer;
import com.kingsrook.qbits.sessionstore.SessionCodec;
import com.kingsrook.qbits.sessionstore.StoredSessionSchema;
import com.kingsrook.qqq.backend.core.actions.tables.QueryAction;
import com.kingsrook.qqq.backend.core.context.QContext;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.instances.QInstanceValidator;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QueryInput;
import com.kingsrook.qqq.backend.core.model.metadata.QAuthenticationType;
import com.kingsrook.qqq.backend.core.model.metadata.QInstance;
import com.kingsrook.qqq.backend.core.model.metadata.authentication.QAuthenticationMetaData;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.model.session.QUser;
import com.kingsrook.qqq.backend.module.postgres.model.metadata.PostgreSQLBackendMetaData;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/*******************************************************************************
 ** The TABLE_BASED provider on a real PostgreSQL 17, with the production
 ** separation of identities: a schema OWNER applies the DDL once, and the
 ** provider runs as a DML-only role that owns nothing and cannot create or alter
 ** anything.  Two application instances (separate QInstances and providers)
 ** share the one database, as replicas of the host would.
 *******************************************************************************/
class TableBasedSessionStorePostgresIT
{
   private static final String OWNER   = "qbit_owner";
   private static final String RUNTIME = "qbit_runtime";
   private static final String BACKEND = "sessionsPg";
   private static final String TABLE   = "qbitSessionStoreEntry";

   private static GenericContainer<?> postgres;
   private static String              host;
   private static int                 port;

   private QSessionStoreQBitConfig config;
   private QInstance               instanceA;
   private QInstance               instanceB;
   private QSessionStoreProviderInterface providerA;
   private QSessionStoreProviderInterface providerB;



   /***************************************************************************
    ** One PG17, owner-created schema, DML-only runtime role.
    ***************************************************************************/
   @BeforeAll
   static void startDatabase() throws Exception
   {
      postgres = new GenericContainer<>("postgres:17-alpine")
         .withEnv("POSTGRES_PASSWORD", "super-synthetic")
         .withExposedPorts(5432)
         .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2).withStartupTimeout(Duration.ofMinutes(2)));
      postgres.start();
      host = postgres.getHost();
      port = postgres.getMappedPort(5432);

      try(Connection admin = connect("postgres", "super-synthetic", "postgres"); Statement statement = admin.createStatement())
      {
         statement.execute("CREATE ROLE " + OWNER + " LOGIN PASSWORD 'owner-synthetic'");
         statement.execute("CREATE ROLE " + RUNTIME + " LOGIN PASSWORD 'runtime-synthetic'");
         statement.execute("CREATE DATABASE sessions OWNER " + OWNER);
         statement.execute("REVOKE ALL ON DATABASE sessions FROM PUBLIC");
         statement.execute("GRANT CONNECT ON DATABASE sessions TO " + RUNTIME);
      }
      try(Connection owner = connect(OWNER, "owner-synthetic", "sessions"); Statement statement = owner.createStatement())
      {
         statement.execute("REVOKE ALL ON SCHEMA public FROM PUBLIC");
         statement.execute("GRANT USAGE ON SCHEMA public TO " + RUNTIME);
         String ddl = StoredSessionSchema.postgresDdl(configFor());
         statement.execute(ddl);
         statement.execute(ddl); // idempotent
         String table = StoredSessionSchema.physicalTableName(configFor());
         statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON " + StoredSessionSchema.quote(table) + " TO " + RUNTIME);
      }
   }



   /***************************************************************************
    ** Stop the database.
    ***************************************************************************/
   @AfterAll
   static void stopDatabase()
   {
      if(postgres != null)
      {
         postgres.stop();
      }
   }



   /***************************************************************************
    ** Fresh table content and two runtime instances per test.
    ***************************************************************************/
   @BeforeEach
   void setUp() throws Exception
   {
      try(Connection owner = connect(OWNER, "owner-synthetic", "sessions"); Statement statement = owner.createStatement())
      {
         statement.execute("DELETE FROM " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(configFor())));
      }
      config = configFor();
      instanceA = instance();
      instanceB = instance();
      QContext.init(instanceA, new QSession());
      providerA = QSessionStoreProviderFactory.createProvider(instanceA, config);
      QContext.init(instanceB, new QSession());
      providerB = QSessionStoreProviderFactory.createProvider(instanceB, config);
   }



   /***************************************************************************
    ** Clear the context.
    ***************************************************************************/
   @AfterEach
   void tearDown()
   {
      QContext.clear();
   }



   /***************************************************************************
    ** Store and load as the DML-only role; a second instance sees it, and a
    ** removal on either instance revokes it on both.
    ***************************************************************************/
   @Test
   void testSharedAcrossInstancesAndRevocation()
   {
      String id = UUID.randomUUID().toString();
      run(instanceA, () -> providerA.store(id, session(id, "alice", "tenant-a", "orders.read"), Duration.ofMinutes(10)));

      QSession seen = on(instanceB, () -> providerB.load(id)).orElseThrow();
      assertThat(seen.getUuid()).isEqualTo(id);
      assertThat(seen.getUser().getIdReference()).isEqualTo("alice");
      assertThat(seen.getValue("tenant")).isEqualTo("tenant-a");
      assertThat(seen.getPermissions()).containsExactly("orders.read");

      run(instanceB, () -> providerB.remove(id));
      assertThat(on(instanceA, () -> providerA.load(id))).isEmpty();
      assertThat(on(instanceA, () -> providerA.loadAndTouch(id))).isEmpty();
      assertThat(rows()).isEmpty();
   }



   /***************************************************************************
    ** Re-storing a session replaces what was cached: narrower permissions or a
    ** different tenant never survive as a stale copy; one row remains.
    ***************************************************************************/
   @Test
   void testRestoreReplacesStaleCopy()
   {
      String id = UUID.randomUUID().toString();
      run(instanceA, () -> providerA.store(id, session(id, "alice", "tenant-a", "orders.write", "orders.read"), Duration.ofMinutes(10)));
      run(instanceB, () -> providerB.store(id, session(id, "alice", "tenant-b", "orders.read"), Duration.ofMinutes(10)));

      QSession seen = on(instanceA, () -> providerA.load(id)).orElseThrow();
      assertThat(seen.getValue("tenant")).isEqualTo("tenant-b");
      assertThat(seen.getPermissions()).containsExactly("orders.read");
      assertThat(rows()).hasSize(1);
   }



   /***************************************************************************
    ** Sessions of different actors and tenants stay separate, and a session id
    ** that was never stored loads nothing.
    ***************************************************************************/
   @Test
   void testActorAndTenantSeparation()
   {
      String idAlice = UUID.randomUUID().toString();
      String idBob   = UUID.randomUUID().toString();
      run(instanceA, () -> providerA.store(idAlice, session(idAlice, "alice", "tenant-a", "a.read"), Duration.ofMinutes(10)));
      run(instanceA, () -> providerA.store(idBob, session(idBob, "bob", "tenant-b", "b.read"), Duration.ofMinutes(10)));

      QSession alice = on(instanceB, () -> providerB.load(idAlice)).orElseThrow();
      QSession bob   = on(instanceB, () -> providerB.load(idBob)).orElseThrow();
      assertThat(alice.getUser().getIdReference()).isEqualTo("alice");
      assertThat(alice.getValue("tenant")).isEqualTo("tenant-a");
      assertThat(bob.getUser().getIdReference()).isEqualTo("bob");
      assertThat(bob.getValue("tenant")).isEqualTo("tenant-b");
      assertThat(on(instanceB, () -> providerB.load(UUID.randomUUID().toString()))).isEmpty();
      assertThat(on(instanceB, () -> providerB.load(idAlice.toUpperCase()))).isEmpty();
   }



   /***************************************************************************
    ** The database holds no session id and no id-bearing JSON: only digests.
    ***************************************************************************/
   @Test
   void testDatabaseHoldsNoSessionId() throws Exception
   {
      String id = UUID.randomUUID().toString();
      run(instanceA, () -> providerA.store(id, session(id, "alice", "tenant-a", "orders.read"), Duration.ofMinutes(10)));

      List<String> columns = StoredSessionSchema.physicalColumnNames(config);
      try(Connection owner = connect(OWNER, "owner-synthetic", "sessions"); Statement statement = owner.createStatement();
         ResultSet rs = statement.executeQuery("SELECT * FROM " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(config))))
      {
         assertThat(rs.next()).isTrue();
         for(String column : columns)
         {
            String value = rs.getString(column);
            assertThat(value == null ? "" : value).as(column).doesNotContain(id);
         }
         assertThat(rs.getString("sessionUuid")).isEqualTo(SessionCodec.key(id));
      }
   }



   /***************************************************************************
    ** An expired row is a miss and is removed; cleanup deletes only expired rows.
    ***************************************************************************/
   @Test
   void testExpiryAndCleanup() throws Exception
   {
      String live    = UUID.randomUUID().toString();
      String expired = UUID.randomUUID().toString();
      String lazy    = UUID.randomUUID().toString();
      run(instanceA, () -> providerA.store(live, session(live, "alice", "t", "p"), Duration.ofMinutes(10)));
      run(instanceA, () -> providerA.store(expired, session(expired, "bob", "t", "p"), Duration.ofMillis(1)));
      run(instanceA, () -> providerA.store(lazy, session(lazy, "carol", "t", "p"), Duration.ofMillis(1)));
      Thread.sleep(50);

      assertThat(on(instanceB, () -> providerB.load(lazy))).isEmpty();
      assertThat(rows()).hasSize(2);

      run(instanceB, providerB::cleanExpired);
      assertThat(rows()).hasSize(1);
      assertThat(on(instanceA, () -> providerA.load(live))).isPresent();
      assertThat(on(instanceA, () -> providerA.load(expired))).isEmpty();
   }



   /***************************************************************************
    ** A row whose identity column no longer matches its envelope is discarded
    ** rather than served.
    ***************************************************************************/
   @Test
   void testTamperedRowIsDiscarded() throws Exception
   {
      String id = UUID.randomUUID().toString();
      run(instanceA, () -> providerA.store(id, session(id, "alice", "tenant-a", "orders.read"), Duration.ofMinutes(10)));
      try(Connection owner = connect(OWNER, "owner-synthetic", "sessions"); Statement statement = owner.createStatement())
      {
         statement.execute("UPDATE " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(config)) + " SET \"userId\" = 'mallory'");
      }
      assertThat(on(instanceB, () -> providerB.load(id))).isEmpty();
      assertThat(rows()).isEmpty();
   }



   /***************************************************************************
    ** The runtime identity can do DML only: no DDL, no other relation, and the
    ** schema it was given is not its own.
    ***************************************************************************/
   @Test
   void testRuntimeRoleHasNoDdlOrOwnership() throws Exception
   {
      try(Connection runtime = connect(RUNTIME, "runtime-synthetic", "sessions"); Statement statement = runtime.createStatement())
      {
         assertThatThrownBy(() -> statement.execute("CREATE TABLE intruder (id int)")).isInstanceOf(SQLException.class).hasMessageContaining("permission denied");
         assertThatThrownBy(() -> statement.execute("ALTER TABLE " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(config)) + " ADD COLUMN x int")).isInstanceOf(SQLException.class);
         assertThatThrownBy(() -> statement.execute("DROP TABLE " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(config)))).isInstanceOf(SQLException.class);
         assertThatThrownBy(() -> statement.execute("TRUNCATE " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(config)))).isInstanceOf(SQLException.class);
         try(ResultSet rs = statement.executeQuery("SELECT count(*) FROM pg_class c JOIN pg_roles r ON r.oid = c.relowner WHERE r.rolname = '" + RUNTIME + "'"))
         {
            rs.next();
            assertThat(rs.getInt(1)).isZero();
         }
      }
   }



   /***************************************************************************
    ** The table is internal: hidden, and a signed-in user session, however
    ** privileged elsewhere, cannot query it through the core actions.
    ***************************************************************************/
   @Test
   void testTableIsInternal() throws Exception
   {
      QSessionStoreQBitConfig produced = configFor();
      QInstance instance = baseInstance();
      new QSessionStoreQBitProducer().withConfig(produced).produce(instance, "");
      new QInstanceValidator().validate(instance);
      assertThat(instance.getTable(TABLE).getIsHidden()).isTrue();

      QSession user = new QSession();
      user.setUser(new QUser().withIdReference("alice"));
      user.setPermissions(Set.of("everything.read"));
      QContext.init(instance, user);
      assertThatThrownBy(() ->
      {
         QueryInput input = new QueryInput();
         input.setTableName(TABLE);
         new QueryAction().execute(input);
      }).isInstanceOf(QException.class);
   }



   /***************************************************************************
    ** DDL is derived from the producer's metadata, idempotent, and names every
    ** field.
    ***************************************************************************/
   @Test
   void testDdlMatchesMetadata()
   {
      String ddl = StoredSessionSchema.postgresDdl(configFor());
      assertThat(ddl).contains("CREATE TABLE IF NOT EXISTS \"qbitSessionStoreEntry\"").contains("\"sessionUuid\" VARCHAR(64) NOT NULL")
         .contains("GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY").contains("CREATE INDEX IF NOT EXISTS");
      assertThat(StoredSessionSchema.physicalColumnNames(configFor())).containsExactlyInAnyOrder("id", "sessionUuid", "userId", "sessionData", "expiresAt", "createDate", "modifyDate");

      String snake = StoredSessionSchema.postgresDdl(configFor(), com.kingsrook.qqq.backend.core.instances.QInstanceEnricher::inferBackendName);
      assertThat(snake).contains("CREATE TABLE IF NOT EXISTS \"qbit_session_store_entry\"").contains("\"session_uuid\" VARCHAR(64) NOT NULL").contains("\"expires_at\" TIMESTAMP WITH TIME ZONE NOT NULL");
   }



   /***************************************************************************
    ** Run something with the given instance as the QQQ context, as one
    ** application replica would.
    ***************************************************************************/
   private static <T> T on(QInstance instance, java.util.function.Supplier<T> action)
   {
      QContext.init(instance, new QSession());
      return action.get();
   }



   /***************************************************************************
    ** Void variant.
    ***************************************************************************/
   private static void run(QInstance instance, Runnable action)
   {
      QContext.init(instance, new QSession());
      action.run();
   }



   /***************************************************************************
    ** The row count, read as the owner.
    ***************************************************************************/
   private List<String> rows()
   {
      List<String> keys = new ArrayList<>();
      try(Connection owner = connect(OWNER, "owner-synthetic", "sessions"); Statement statement = owner.createStatement();
         ResultSet rs = statement.executeQuery("SELECT \"sessionUuid\" FROM " + StoredSessionSchema.quote(StoredSessionSchema.physicalTableName(config))))
      {
         while(rs.next())
         {
            keys.add(rs.getString(1));
         }
      }
      catch(SQLException e)
      {
         throw new IllegalStateException(e);
      }
      return keys;
   }



   /***************************************************************************
    ** A synthetic session.
    ***************************************************************************/
   private static QSession session(String id, String user, String tenant, String... permissions)
   {
      QSession session = new QSession();
      session.setUuid(id);
      session.setIdReference(id);
      session.setUser(new QUser().withIdReference(user));
      session.setPermissions(Set.of(permissions));
      session.setValue("tenant", tenant);
      return session;
   }



   /***************************************************************************
    ** The provider configuration.
    ***************************************************************************/
   private static QSessionStoreQBitConfig configFor()
   {
      return new QSessionStoreQBitConfig()
         .withProviderType(QSessionStoreProviderType.TABLE_BASED)
         .withBackendName(BACKEND)
         .withTableName(TABLE)
         .withDefaultTtl(Duration.ofMinutes(30))
         .withEnableCleanupProcess(false);
   }



   /***************************************************************************
    ** A runtime application instance on the DML-only role, enriched and
    ** validated the way a started server is.
    ***************************************************************************/
   private static QInstance instance() throws QException
   {
      QInstance instance = baseInstance();
      com.kingsrook.qbits.sessionstore.metadata.StoredSessionTableMetaDataProducer.produce(instance, configFor());
      new QInstanceValidator().validate(instance);
      return instance;
   }



   /***************************************************************************
    ** The application without the qbit: enforcement on, native PG backend as the
    ** DML-only role.
    ***************************************************************************/
   private static QInstance baseInstance()
   {
      QInstance instance = new QInstance();
      instance.setEnforcePermissionsInCoreActions(true);
      instance.withInstanceDefaultAuthentication(new QAuthenticationMetaData().withName("anonymous").withType(QAuthenticationType.FULLY_ANONYMOUS));
      PostgreSQLBackendMetaData backend = new PostgreSQLBackendMetaData();
      backend.setName(BACKEND);
      backend.setHostName(host);
      backend.setPort(port);
      backend.setDatabaseName("sessions");
      backend.setUsername(RUNTIME);
      backend.setPassword("runtime-synthetic");
      instance.addBackend(backend);
      return instance;
   }



   /***************************************************************************
    ** A JDBC connection as a named role.
    ***************************************************************************/
   private static Connection connect(String user, String password, String database) throws SQLException
   {
      return DriverManager.getConnection("jdbc:postgresql://" + host + ":" + port + "/" + database, user, password);
   }

}
