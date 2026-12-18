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


import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import com.kingsrook.qbits.sessionstore.QSessionStoreProviderInterface;
import com.kingsrook.qbits.sessionstore.QSessionStoreQBitConfig;
import com.kingsrook.qbits.sessionstore.SessionCodec;
import com.kingsrook.qbits.sessionstore.model.StoredSession;
import com.kingsrook.qqq.backend.core.actions.tables.CountAction;
import com.kingsrook.qqq.backend.core.actions.tables.DeleteAction;
import com.kingsrook.qqq.backend.core.actions.tables.GetAction;
import com.kingsrook.qqq.backend.core.actions.tables.InsertAction;
import com.kingsrook.qqq.backend.core.actions.tables.UpdateAction;
import com.kingsrook.qqq.backend.core.context.QContext;
import com.kingsrook.qqq.backend.core.exceptions.QException;
import com.kingsrook.qqq.backend.core.logging.QLogger;
import com.kingsrook.qqq.backend.core.model.actions.tables.count.CountInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.delete.DeleteInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.get.GetInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.get.GetOutput;
import com.kingsrook.qqq.backend.core.model.actions.tables.insert.InsertInput;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QCriteriaOperator;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QFilterCriteria;
import com.kingsrook.qqq.backend.core.model.actions.tables.query.QQueryFilter;
import com.kingsrook.qqq.backend.core.model.actions.tables.update.UpdateInput;
import com.kingsrook.qqq.backend.core.model.data.QRecord;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.model.session.QSystemUserSession;
import static com.kingsrook.qqq.backend.core.logging.LogUtils.logPair;


/*******************************************************************************
 ** Table-based session store provider using QQQ table actions.
 ** Best for: multi-instance deployments, persistence across restarts.
 **
 ** Rows are addressed by {@link SessionCodec#key(String)} and hold an envelope that
 ** does not contain the session id, so the table never holds a credential that
 ** resumes a session.  Storing a session that is already present replaces its data:
 ** a stale copy (old permissions, old tenant keys) is never left in place, and when
 ** a store cannot complete the previous copy is removed.
 *******************************************************************************/
public class TableBasedSessionStoreProvider implements QSessionStoreProviderInterface
{
   private static final QLogger LOG = QLogger.getLogger(TableBasedSessionStoreProvider.class);

   private QSessionStoreQBitConfig config;
   private String                  tableName;
   private Duration                defaultTtl;
   private boolean                 sliding;



   /***************************************************************************
    ** Configure the provider.
    ***************************************************************************/
   @Override
   public void configure(QSessionStoreQBitConfig config)
   {
      this.config = config;
      this.tableName = config.applyPrefix(config.getTableName());
      this.defaultTtl = config.getDefaultTtl();
      this.sliding = !Boolean.FALSE.equals(config.getEnableSlidingExpiration());
      LOG.info("TableBased session store configured", logPair("tableName", tableName));
   }



   /***************************************************************************
    ** Store a session with the given TTL, replacing any existing copy.
    ***************************************************************************/
   @Override
   public void store(String sessionUuid, QSession session, Duration ttl)
   {
      String key = SessionCodec.key(sessionUuid);
      try
      {
         Duration effectiveTtl = ttl != null ? ttl : defaultTtl;
         Instant  expiresAt    = Instant.now().plus(effectiveTtl);
         String   stored       = SessionCodec.encode(sessionUuid, session);
         String   userId       = session.getUser() != null ? session.getUser().getIdReference() : null;

         runWithSystemSession(() ->
         {
            try
            {
               upsert(key, userId, stored, expiresAt);
            }
            catch(QException e)
            {
               ///////////////////////////////////////////////////////////////////////
               // two instances storing the same new session race on the unique key: //
               // the loser retries once, as an update                               //
               ///////////////////////////////////////////////////////////////////////
               upsert(key, userId, stored, expiresAt);
            }
            return null;
         });

         LOG.debug("Stored session", logPair("session", SessionCodec.logTag(sessionUuid)), logPair("expiresAt", expiresAt));
      }
      catch(Exception e)
      {
         LOG.warn("Failed to store session", logPair("session", SessionCodec.logTag(sessionUuid)), e);
         remove(sessionUuid);
      }
   }



   /***************************************************************************
    ** Insert or update the one row for a key.
    ***************************************************************************/
   private void upsert(String key, String userId, String stored, Instant expiresAt) throws QException
   {
      QRecord existing = get(key);
      if(existing == null)
      {
         InsertInput insertInput = new InsertInput();
         insertInput.setTableName(tableName);
         insertInput.setRecords(List.of(new QRecord()
            .withValue(StoredSession.FIELD_SESSION_UUID, key)
            .withValue(StoredSession.FIELD_USER_ID, userId)
            .withValue(StoredSession.FIELD_SESSION_DATA, stored)
            .withValue(StoredSession.FIELD_EXPIRES_AT, expiresAt)));
         requireNoErrors(new InsertAction().execute(insertInput).getRecords());
      }
      else
      {
         UpdateInput updateInput = new UpdateInput();
         updateInput.setTableName(tableName);
         updateInput.setRecords(List.of(new QRecord()
            .withValue("id", existing.getValue("id"))
            .withValue(StoredSession.FIELD_USER_ID, userId)
            .withValue(StoredSession.FIELD_SESSION_DATA, stored)
            .withValue(StoredSession.FIELD_EXPIRES_AT, expiresAt)));
         requireNoErrors(new UpdateAction().execute(updateInput).getRecords());
      }
   }



   /***************************************************************************
    ** A record-level error (unique key, constraint) is a failed store.
    ***************************************************************************/
   private static void requireNoErrors(List<QRecord> records) throws QException
   {
      for(QRecord record : records)
      {
         if(record.getErrors() != null && !record.getErrors().isEmpty())
         {
            throw new QException("Session store write was rejected");
         }
      }
   }



   /***************************************************************************
    ** The stored row for a storage key, or null.
    ***************************************************************************/
   private QRecord get(String key) throws QException
   {
      GetInput getInput = new GetInput();
      getInput.setTableName(tableName);
      getInput.setUniqueKey(Map.of(StoredSession.FIELD_SESSION_UUID, key));
      GetOutput getOutput = new GetAction().execute(getInput);
      return getOutput.getRecord();
   }



   /***************************************************************************
    ** Load a session by id.
    ***************************************************************************/
   @Override
   public Optional<QSession> load(String sessionUuid)
   {
      return read(sessionUuid, false);
   }



   /***************************************************************************
    ** Load a session and, when sliding expiration is on, renew it.
    ***************************************************************************/
   @Override
   public Optional<QSession> loadAndTouch(String sessionUuid)
   {
      return read(sessionUuid, sliding);
   }



   /***************************************************************************
    ** Shared read: expired, unreadable and mismatched rows are removed and
    ** reported as a miss.
    ***************************************************************************/
   private Optional<QSession> read(String sessionUuid, boolean touch)
   {
      String key = SessionCodec.key(sessionUuid);
      try
      {
         return runWithSystemSession(() ->
         {
            QRecord record = get(key);
            if(record == null)
            {
               return Optional.<QSession>empty();
            }

            Instant expiresAt = record.getValueInstant(StoredSession.FIELD_EXPIRES_AT);
            if(expiresAt != null && Instant.now().isAfter(expiresAt))
            {
               deleteByKey(key);
               LOG.debug("Session expired", logPair("session", SessionCodec.logTag(sessionUuid)));
               return Optional.<QSession>empty();
            }

            QSession session;
            try
            {
               session = SessionCodec.decode(sessionUuid, record.getValueString(StoredSession.FIELD_SESSION_DATA));
               String storedUser  = record.getValueString(StoredSession.FIELD_USER_ID);
               String sessionUser = session.getUser() != null ? session.getUser().getIdReference() : null;
               if(!Objects.equals(storedUser, sessionUser))
               {
                  throw new IOException("Stored session identity does not match its row");
               }
            }
            catch(IOException | RuntimeException e)
            {
               deleteByKey(key);
               LOG.warn("Discarded an unreadable stored session", logPair("session", SessionCodec.logTag(sessionUuid)));
               return Optional.<QSession>empty();
            }

            if(touch)
            {
               UpdateInput updateInput = new UpdateInput();
               updateInput.setTableName(tableName);
               updateInput.setRecords(List.of(new QRecord()
                  .withValue("id", record.getValue("id"))
                  .withValue(StoredSession.FIELD_EXPIRES_AT, Instant.now().plus(defaultTtl))));
               new UpdateAction().execute(updateInput);
            }
            return Optional.of(session);
         });
      }
      catch(Exception e)
      {
         LOG.warn("Failed to load session", logPair("session", SessionCodec.logTag(sessionUuid)), e);
         return Optional.empty();
      }
   }



   /***************************************************************************
    ** Remove a session by id.
    ***************************************************************************/
   @Override
   public void remove(String sessionUuid)
   {
      try
      {
         runWithSystemSession(() ->
         {
            deleteByKey(SessionCodec.key(sessionUuid));
            return null;
         });
         LOG.debug("Removed session", logPair("session", SessionCodec.logTag(sessionUuid)));
      }
      catch(Exception e)
      {
         LOG.warn("Failed to remove session", logPair("session", SessionCodec.logTag(sessionUuid)), e);
      }
   }



   /***************************************************************************
    ** Delete the row for a storage key.
    ***************************************************************************/
   private void deleteByKey(String key) throws QException
   {
      DeleteInput deleteInput = new DeleteInput();
      deleteInput.setTableName(tableName);
      deleteInput.setQueryFilter(new QQueryFilter()
         .withCriteria(new QFilterCriteria(StoredSession.FIELD_SESSION_UUID, QCriteriaOperator.EQUALS, key)));
      new DeleteAction().execute(deleteInput);
   }



   /***************************************************************************
    ** Touch a session to reset its TTL; never recreates a missing session.
    ***************************************************************************/
   @Override
   public void touch(String sessionUuid)
   {
      try
      {
         Instant newExpiresAt = Instant.now().plus(defaultTtl);

         runWithSystemSession(() ->
         {
            QRecord record = get(SessionCodec.key(sessionUuid));
            if(record != null)
            {
               UpdateInput updateInput = new UpdateInput();
               updateInput.setTableName(tableName);
               updateInput.setRecords(List.of(new QRecord()
                  .withValue("id", record.getValue("id"))
                  .withValue(StoredSession.FIELD_EXPIRES_AT, newExpiresAt)));
               new UpdateAction().execute(updateInput);
            }
            return null;
         });

         LOG.debug("Touched session", logPair("session", SessionCodec.logTag(sessionUuid)), logPair("newExpiresAt", newExpiresAt));
      }
      catch(Exception e)
      {
         LOG.warn("Failed to touch session", logPair("session", SessionCodec.logTag(sessionUuid)), e);
      }
   }



   /***************************************************************************
    ** Get the default TTL for sessions.
    ***************************************************************************/
   @Override
   public Duration getDefaultTtl()
   {
      return defaultTtl;
   }



   /***************************************************************************
    ** Clean up expired sessions.
    ***************************************************************************/
   @Override
   public void cleanExpired()
   {
      try
      {
         runWithSystemSession(() ->
         {
            DeleteInput deleteInput = new DeleteInput();
            deleteInput.setTableName(tableName);
            deleteInput.setQueryFilter(new QQueryFilter()
               .withCriteria(new QFilterCriteria(StoredSession.FIELD_EXPIRES_AT, QCriteriaOperator.LESS_THAN, Instant.now())));
            new DeleteAction().execute(deleteInput);
            return null;
         });

         LOG.info("Cleaned expired sessions from table");
      }
      catch(Exception e)
      {
         LOG.warn("Failed to clean expired sessions", e);
      }
   }



   /***************************************************************************
    ** Get provider status.
    ***************************************************************************/
   @Override
   public String status()
   {
      try
      {
         long count = runWithSystemSession(() ->
         {
            CountInput countInput = new CountInput();
            countInput.setTableName(tableName);
            return new CountAction().execute(countInput).getCount().longValue();
         });
         return "TableBased: " + count + " sessions in " + tableName;
      }
      catch(Exception e)
      {
         return "TableBased: error - " + e.getMessage();
      }
   }



   /***************************************************************************
    ** Run an operation with a system user session.
    ***************************************************************************/
   private <T> T runWithSystemSession(QContextOperation<T> operation) throws QException
   {
      QSession originalSession = QContext.getQSession();
      try
      {
         QContext.setQSession(new QSystemUserSession());
         return operation.run();
      }
      finally
      {
         QContext.setQSession(originalSession);
      }
   }



   /***************************************************************************
    ** Functional interface for operations that need system session context.
    ***************************************************************************/
   @FunctionalInterface
   private interface QContextOperation<T>
   {
      /***************************************************************************
       ** Execute the store operation with the system session installed.
       ***************************************************************************/
      T run() throws QException;
   }

}
