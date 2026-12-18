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


import java.time.Duration;
import java.util.Optional;
import com.kingsrook.qbits.sessionstore.QSessionStoreProviderInterface;
import com.kingsrook.qbits.sessionstore.QSessionStoreQBitConfig;
import com.kingsrook.qbits.sessionstore.SessionCodec;
import com.kingsrook.qqq.backend.core.logging.QLogger;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.utils.StringUtils;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import static com.kingsrook.qqq.backend.core.logging.LogUtils.logPair;


/*******************************************************************************
 ** Redis session store provider using Jedis client.
 ** Best for: distributed HA deployments, horizontal scaling.
 *******************************************************************************/
public class RedisSessionStoreProvider implements QSessionStoreProviderInterface
{
   private static final QLogger LOG = QLogger.getLogger(RedisSessionStoreProvider.class);

   private QSessionStoreQBitConfig config;
   private JedisPool               jedisPool;
   private String                  keyPrefix;
   private Duration                defaultTtl;



   /***************************************************************************
    ** Configure the provider.
    ***************************************************************************/
   @Override
   public void configure(QSessionStoreQBitConfig config)
   {
      this.config = config;
      this.keyPrefix = config.getRedisKeyPrefix();
      this.defaultTtl = config.getDefaultTtl();

      JedisPoolConfig poolConfig = new JedisPoolConfig();
      poolConfig.setMaxTotal(128);
      poolConfig.setMaxIdle(128);
      poolConfig.setMinIdle(16);
      poolConfig.setTestOnBorrow(true);
      poolConfig.setTestOnReturn(true);
      poolConfig.setTestWhileIdle(true);

      if(StringUtils.hasContent(config.getRedisPassword()))
      {
         this.jedisPool = new JedisPool(poolConfig, config.getRedisHost(), config.getRedisPort(), 2000, config.getRedisPassword());
      }
      else
      {
         this.jedisPool = new JedisPool(poolConfig, config.getRedisHost(), config.getRedisPort());
      }

      LOG.info("Redis session store configured", logPair("host", config.getRedisHost()), logPair("port", config.getRedisPort()));
   }



   /***************************************************************************
    ** Build the Redis key for a session UUID.
    ***************************************************************************/
   private String buildKey(String sessionUuid)
   {
      return keyPrefix + SessionCodec.key(sessionUuid);
   }



   /***************************************************************************
    ** Store a session with the given TTL.
    ***************************************************************************/
   @Override
   public void store(String sessionUuid, QSession session, Duration ttl)
   {
      try(Jedis jedis = jedisPool.getResource())
      {
         Duration effectiveTtl = ttl != null ? ttl : defaultTtl;
         String key = buildKey(sessionUuid);
         String sessionJson = SessionCodec.encode(sessionUuid, session);

         jedis.setex(key, effectiveTtl.toSeconds(), sessionJson);
         LOG.debug("Stored session in Redis", logPair("session", SessionCodec.logTag(sessionUuid)), logPair("ttlSeconds", effectiveTtl.toSeconds()));
      }
      catch(Exception e)
      {
         LOG.warn("Failed to store session in Redis", logPair("session", SessionCodec.logTag(sessionUuid)), e);
      }
   }



   /***************************************************************************
    ** Load a session by UUID.
    ***************************************************************************/
   @Override
   public Optional<QSession> load(String sessionUuid)
   {
      try(Jedis jedis = jedisPool.getResource())
      {
         String key = buildKey(sessionUuid);
         String sessionJson = jedis.get(key);

         if(sessionJson == null)
         {
            return Optional.empty();
         }

         QSession session = SessionCodec.decode(sessionUuid, sessionJson);
         return Optional.of(session);
      }
      catch(Exception e)
      {
         LOG.warn("Failed to load session from Redis", logPair("session", SessionCodec.logTag(sessionUuid)), e);
         return Optional.empty();
      }
   }



   /***************************************************************************
    ** Remove a session by UUID.
    ***************************************************************************/
   @Override
   public void remove(String sessionUuid)
   {
      try(Jedis jedis = jedisPool.getResource())
      {
         String key = buildKey(sessionUuid);
         jedis.del(key);
         LOG.debug("Removed session from Redis", logPair("session", SessionCodec.logTag(sessionUuid)));
      }
      catch(Exception e)
      {
         LOG.warn("Failed to remove session from Redis", logPair("session", SessionCodec.logTag(sessionUuid)), e);
      }
   }



   /***************************************************************************
    ** Touch a session to reset its TTL.
    ***************************************************************************/
   @Override
   public void touch(String sessionUuid)
   {
      try(Jedis jedis = jedisPool.getResource())
      {
         String key = buildKey(sessionUuid);
         jedis.expire(key, defaultTtl.toSeconds());
         LOG.debug("Touched session in Redis", logPair("session", SessionCodec.logTag(sessionUuid)), logPair("newTtlSeconds", defaultTtl.toSeconds()));
      }
      catch(Exception e)
      {
         LOG.warn("Failed to touch session in Redis", logPair("session", SessionCodec.logTag(sessionUuid)), e);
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
    ** Load a session and touch it in a single operation.
    **
    ** Uses GETEX command (Redis 6.2+) for atomic get-and-reset-TTL when available,
    ** falling back to separate GET + EXPIRE commands for older Redis versions.
    ***************************************************************************/
   @Override
   public Optional<QSession> loadAndTouch(String sessionUuid)
   {
      try(Jedis jedis = jedisPool.getResource())
      {
         String key = buildKey(sessionUuid);

         ///////////////////////////////////////////////////////////////////////
         // Try GETEX first (Redis 6.2+) - atomic get with TTL reset         //
         // Fallback to GET + EXPIRE for older Redis versions                 //
         ///////////////////////////////////////////////////////////////////////
         String sessionJson;
         try
         {
            sessionJson = jedis.getEx(key, redis.clients.jedis.params.GetExParams.getExParams().ex(defaultTtl.toSeconds()));
         }
         catch(Exception e)
         {
            ///////////////////////////////
            // GETEX not available, use fallback //
            ///////////////////////////////
            LOG.debug("GETEX not available, using GET+EXPIRE fallback", e);
            sessionJson = jedis.get(key);
            if(sessionJson != null)
            {
               jedis.expire(key, defaultTtl.toSeconds());
            }
         }

         if(sessionJson == null)
         {
            return Optional.empty();
         }

         QSession session = SessionCodec.decode(sessionUuid, sessionJson);
         LOG.debug("Loaded and touched session in Redis", logPair("session", SessionCodec.logTag(sessionUuid)), logPair("newTtlSeconds", defaultTtl.toSeconds()));
         return Optional.of(session);
      }
      catch(Exception e)
      {
         LOG.warn("Failed to load and touch session in Redis", logPair("session", SessionCodec.logTag(sessionUuid)), e);
         return Optional.empty();
      }
   }



   /***************************************************************************
    ** Clean up expired sessions. Redis handles TTL natively, so this is a no-op.
    ***************************************************************************/
   @Override
   public void cleanExpired()
   {
      // Redis handles TTL-based expiration natively - nothing to do here
      LOG.debug("Redis handles TTL expiration natively - no cleanup needed");
   }



   /***************************************************************************
    ** Get provider status.
    ***************************************************************************/
   @Override
   public String status()
   {
      try(Jedis jedis = jedisPool.getResource())
      {
         String info = jedis.info("keyspace");
         return "Redis: connected to " + config.getRedisHost() + ":" + config.getRedisPort();
      }
      catch(Exception e)
      {
         return "Redis: error - " + e.getMessage();
      }
   }

}
