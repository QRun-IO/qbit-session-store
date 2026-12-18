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
import java.util.Set;
import com.kingsrook.qqq.backend.core.model.session.QSession;
import com.kingsrook.qqq.backend.core.model.session.QUser;
import com.kingsrook.qqq.backend.core.utils.JsonUtils;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/*******************************************************************************
 ** Unit tests for the at-rest rules shared by the persistent providers.
 *******************************************************************************/
class SessionCodecTest
{
   private static final String ID = "3f1b6d3c-6b0e-4f2d-9d52-0a7d9ad1c001";



   /***************************************************************************
    ** The key is a stable one-way digest that does not contain the id.
    ***************************************************************************/
   @Test
   void testKeyIsStableDigestWithoutId()
   {
      String key = SessionCodec.key(ID);
      assertThat(key).matches("[0-9a-f]{64}").doesNotContain(ID).isEqualTo(SessionCodec.key(ID)).isNotEqualTo(SessionCodec.key(ID + "x"));
      assertThat(SessionCodec.logTag(ID)).hasSize(12).doesNotContain(ID);
      assertThat(SessionCodec.logTag(null)).isEqualTo("none");
      assertThatThrownBy(() -> SessionCodec.key(" ")).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> SessionCodec.key(null)).isInstanceOf(NullPointerException.class);
   }



   /***************************************************************************
    ** The stored text never contains the id, and decoding restores it.
    ***************************************************************************/
   @Test
   void testEncodeRemovesIdAndDecodeRestoresIt() throws IOException
   {
      QSession session = new QSession();
      session.setUuid(ID);
      session.setIdReference(ID);
      session.setUser(new QUser().withIdReference("alice"));
      session.setPermissions(Set.of("p.read"));
      session.setValue("tenant", "t-1");

      String stored = SessionCodec.encode(ID, session);
      assertThat(stored).doesNotContain(ID).contains("alice").contains("p.read");

      QSession decoded = SessionCodec.decode(ID, stored);
      assertThat(decoded.getUuid()).isEqualTo(ID);
      assertThat(decoded.getIdReference()).isEqualTo(ID);
      assertThat(decoded.getUser().getIdReference()).isEqualTo("alice");
      assertThat(decoded.getPermissions()).containsExactly("p.read");
      assertThat(decoded.getValue("tenant")).isEqualTo("t-1");
   }



   /***************************************************************************
    ** A session whose id reference differs from its uuid keeps its own value.
    ***************************************************************************/
   @Test
   void testDifferingIdReferenceIsKept() throws IOException
   {
      QSession session = new QSession();
      session.setUuid(ID);
      session.setIdReference("alice@example.com");

      QSession decoded = SessionCodec.decode(ID, SessionCodec.encode(ID, session));
      assertThat(decoded.getUuid()).isEqualTo(ID);
      assertThat(decoded.getIdReference()).isEqualTo("alice@example.com");
   }



   /***************************************************************************
    ** An envelope read under another id, a legacy plain session, and junk are all refused.
    ***************************************************************************/
   @Test
   void testForeignLegacyAndJunkAreRefused()
   {
      String stored = SessionCodec.encode(ID, new QSession().withValue("k", "v"));
      assertThatThrownBy(() -> SessionCodec.decode(ID + "other", stored)).isInstanceOf(IOException.class);
      assertThatThrownBy(() -> SessionCodec.decode(ID, JsonUtils.toJson(new QSession().withValue("k", "v")))).isInstanceOf(IOException.class);
      assertThatThrownBy(() -> SessionCodec.decode(ID, "not json")).isInstanceOf(IOException.class);
      assertThatThrownBy(() -> SessionCodec.decode(ID, stored.replace("\"v\":1", "\"v\":2"))).isInstanceOf(IOException.class);
   }

}
