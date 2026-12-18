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

package com.kingsrook.qbits.sessionstore;


import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.utils.JsonUtils;
import org.json.JSONObject;


/*******************************************************************************
 ** Shared at-rest rules for every persistent provider.
 **
 ** A session id is the credential that resumes the session (the cookie value of a
 ** native login), so it is never written to a table, Redis key, log line or the
 ** stored JSON.  Providers address a session by {@link #key(String)} (a one-way
 ** digest) and store {@link #encode(String, QSession)}, an envelope whose session
 ** has its own uuid and id reference removed; {@link #decode(String, String)}
 ** restores them from the id the caller presented.  A reader that does not hold
 ** the id therefore cannot resume anything from a copy of the store, and an
 ** envelope read under another id is refused.
 *******************************************************************************/
public final class SessionCodec
{
   private static final String KEY_DOMAIN = "qbit-session-store:v1:";
   private static final int    VERSION    = 1;
   private static final int    LOG_LENGTH = 12;



   /***************************************************************************
    ** Utility class.
    ***************************************************************************/
   private SessionCodec()
   {
   }



   /***************************************************************************
    ** The storage key for a session id: lower-case hex SHA-256 of a domain
    ** separated id.
    ***************************************************************************/
   public static String key(String sessionId)
   {
      Objects.requireNonNull(sessionId, "Session id is required");
      if(sessionId.isBlank())
      {
         throw new IllegalArgumentException("Session id is required");
      }
      try
      {
         return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((KEY_DOMAIN + sessionId).getBytes(StandardCharsets.UTF_8)));
      }
      catch(NoSuchAlgorithmException e)
      {
         throw new IllegalStateException("SHA-256 is unavailable", e);
      }
   }



   /***************************************************************************
    ** A short non-reversible tag for log lines.
    ***************************************************************************/
   public static String logTag(String sessionId)
   {
      return sessionId == null || sessionId.isBlank() ? "none" : key(sessionId).substring(0, LOG_LENGTH);
   }



   /***************************************************************************
    ** Serialize a session for storage under the given id, without the id.
    ***************************************************************************/
   public static String encode(String sessionId, QSession session)
   {
      Objects.requireNonNull(session, "Session is required");
      JSONObject stored        = new JSONObject(JsonUtils.toJson(session));
      boolean    uuidStripped  = sessionId.equals(stored.optString("uuid", null));
      boolean    refStripped   = sessionId.equals(stored.optString("idReference", null));
      if(uuidStripped)
      {
         stored.remove("uuid");
      }
      if(refStripped)
      {
         stored.remove("idReference");
      }
      return new JSONObject()
         .put("v", VERSION)
         .put("keyDigest", key(sessionId))
         .put("uuidIsId", uuidStripped)
         .put("idReferenceIsId", refStripped)
         .put("session", stored)
         .toString();
   }



   /***************************************************************************
    ** Restore a stored envelope for the id the caller presented; anything that
    ** is not an envelope for exactly this id is refused.
    ***************************************************************************/
   public static QSession decode(String sessionId, String json) throws IOException
   {
      JSONObject envelope;
      try
      {
         envelope = new JSONObject(json);
      }
      catch(RuntimeException e)
      {
         throw new IOException("Stored session is not readable", e);
      }
      if(envelope.optInt("v", -1) != VERSION || !envelope.has("session") || !key(sessionId).equals(envelope.optString("keyDigest", null)))
      {
         throw new IOException("Stored session does not belong to the presented id");
      }
      JSONObject stored = envelope.getJSONObject("session");
      if(envelope.optBoolean("uuidIsId"))
      {
         stored.put("uuid", sessionId);
      }
      if(envelope.optBoolean("idReferenceIsId"))
      {
         stored.put("idReference", sessionId);
      }
      return JsonUtils.toObject(stored.toString(), QSession.class);
   }

}
