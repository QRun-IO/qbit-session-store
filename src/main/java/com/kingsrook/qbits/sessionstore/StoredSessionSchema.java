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


import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import com.kingsrook.qbits.sessionstore.metadata.StoredSessionTableMetaDataProducer;
import com.kingsrook.qbits.sessionstore.model.StoredSession;
import com.kingsrook.qqq.backend.core.model.metadata.QInstance;
import com.kingsrook.qqq.backend.core.model.metadata.fields.QFieldMetaData;
import com.kingsrook.qqq.backend.core.model.metadata.tables.QTableMetaData;


/*******************************************************************************
 ** The PostgreSQL schema of the TABLE_BASED provider, derived from the very table
 ** metadata the producer installs, so the two cannot drift apart.  A migration
 ** identity (the schema owner) applies it once; the provider itself only ever does
 ** DML and needs no DDL, history or ownership rights.
 **
 ** QQQ quotes every identifier, so by default the physical names are exactly the
 ** metadata names (quoted).  An application that maps the table onto another naming
 ** rule (for example snake_case through RDBMSTableBackendDetails and field backend
 ** names) passes that rule as the naming function, and gets the matching DDL.
 *******************************************************************************/
public final class StoredSessionSchema
{
   private static final UnaryOperator<String> EXACT = UnaryOperator.identity();



   /***************************************************************************
    ** Utility class.
    ***************************************************************************/
   private StoredSessionSchema()
   {
   }



   /***************************************************************************
    ** The physical table name (exact metadata name).
    ***************************************************************************/
   public static String physicalTableName(QSessionStoreQBitConfig config)
   {
      return physicalTableName(config, EXACT);
   }



   /***************************************************************************
    ** The physical table name under a naming rule.
    ***************************************************************************/
   public static String physicalTableName(QSessionStoreQBitConfig config, UnaryOperator<String> naming)
   {
      return naming.apply(config.applyPrefix(config.getTableName()));
   }



   /***************************************************************************
    ** The physical column names (exact metadata names).
    ***************************************************************************/
   public static List<String> physicalColumnNames(QSessionStoreQBitConfig config)
   {
      return physicalColumnNames(config, EXACT);
   }



   /***************************************************************************
    ** The physical column names under a naming rule.
    ***************************************************************************/
   public static List<String> physicalColumnNames(QSessionStoreQBitConfig config, UnaryOperator<String> naming)
   {
      List<String> names = new ArrayList<>();
      for(QFieldMetaData field : table(config).getFields().values())
      {
         names.add(naming.apply(field.getName()));
      }
      return names;
   }



   /***************************************************************************
    ** Idempotent DDL with exact names.
    ***************************************************************************/
   public static String postgresDdl(QSessionStoreQBitConfig config)
   {
      return postgresDdl(config, EXACT);
   }



   /***************************************************************************
    ** Idempotent DDL under a naming rule: the table, its unique key on the
    ** session-key digest and an index serving expiry cleanup.  Identifiers are
    ** always quoted, as QQQ quotes them in its own statements.
    ***************************************************************************/
   public static String postgresDdl(QSessionStoreQBitConfig config, UnaryOperator<String> naming)
   {
      QTableMetaData table = table(config);
      String         name  = physicalTableName(config, naming);
      String         key   = naming.apply(StoredSession.FIELD_SESSION_UUID);
      String         exp   = naming.apply(StoredSession.FIELD_EXPIRES_AT);
      List<String>   lines = new ArrayList<>();
      for(QFieldMetaData field : table.getFields().values())
      {
         lines.add("   " + quote(naming.apply(field.getName())) + " " + type(table, field));
      }
      lines.add("   CONSTRAINT " + quote("uq_" + name + "_" + key) + " UNIQUE (" + quote(key) + ")");

      return "CREATE TABLE IF NOT EXISTS " + quote(name) + " (\n" + String.join(",\n", lines) + "\n);\n"
         + "CREATE INDEX IF NOT EXISTS " + quote("ix_" + name + "_" + exp) + " ON " + quote(name) + " (" + quote(exp) + ");\n";
   }



   /***************************************************************************
    ** Quote an identifier.
    ***************************************************************************/
   public static String quote(String identifier)
   {
      return "\"" + identifier.replace("\"", "\"\"") + "\"";
   }



   /***************************************************************************
    ** The producer's table, built in a scratch instance.
    ***************************************************************************/
   private static QTableMetaData table(QSessionStoreQBitConfig config)
   {
      QInstance scratch = new QInstance();
      StoredSessionTableMetaDataProducer.produce(scratch, config);
      return scratch.getTable(config.applyPrefix(config.getTableName()));
   }



   /***************************************************************************
    ** Column type and constraints of one field.
    ***************************************************************************/
   private static String type(QTableMetaData table, QFieldMetaData field)
   {
      if(field.getName().equals(table.getPrimaryKeyField()))
      {
         return "INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY";
      }
      String base = switch(field.getType())
      {
         case STRING, PASSWORD -> field.getMaxLength() == null ? "TEXT" : "VARCHAR(" + field.getMaxLength() + ")";
         case TEXT, HTML -> "TEXT";
         case DATE_TIME -> "TIMESTAMP WITH TIME ZONE";
         default -> throw new IllegalStateException("Unsupported stored-session field type " + field.getType());
      };
      return base + (Boolean.TRUE.equals(field.getIsRequired()) ? " NOT NULL" : "");
   }

}
