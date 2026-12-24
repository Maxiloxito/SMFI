package cl.smfi.repository

import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

internal fun <T> DataSource.query(sql: String, params: List<Any?> = emptyList(), map: (ResultSet) -> T): List<T> =
    connection.use { it.query(sql, params, map) }

internal fun DataSource.update(sql: String, params: List<Any?> = emptyList()): Int =
    connection.use { it.update(sql, params) }

internal fun DataSource.insertReturningId(sql: String, params: List<Any?> = emptyList()): Long =
    connection.use { it.insertReturningId(sql, params) }

internal fun <T> Connection.query(sql: String, params: List<Any?> = emptyList(), map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
    }

internal fun Connection.update(sql: String, params: List<Any?> = emptyList()): Int =
    prepareStatement(sql).use { statement ->
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
    }

internal fun Connection.insertReturningId(sql: String, params: List<Any?> = emptyList()): Long =
    prepareStatement(sql, Statement.RETURN_GENERATED_KEYS).use { statement ->
        params.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.executeUpdate()
        statement.generatedKeys.use { keys ->
            check(keys.next()) { "La inserción no devolvió identificador" }
            keys.getLong(1)
        }
    }

internal fun <T> DataSource.inTransaction(block: (Connection) -> T): T =
    inTransaction(null, block)

internal fun <T> DataSource.inTransaction(isolation: Int?, block: (Connection) -> T): T =
    connection.use { connection ->
        val previousAutoCommit = connection.autoCommit
        val previousIsolation = connection.transactionIsolation
        if (isolation != null) connection.transactionIsolation = isolation
        connection.autoCommit = false
        try {
            val result = block(connection)
            connection.commit()
            result
        } catch (error: Throwable) {
            connection.rollback()
            throw error
        } finally {
            connection.autoCommit = previousAutoCommit
            if (isolation != null) connection.transactionIsolation = previousIsolation
        }
    }

internal fun <T> DataSource.writeOn(transaction: Connection?, block: (Connection) -> T): T =
    if (transaction == null) inTransaction(block = block) else block(transaction)

internal fun <T> DataSource.queryOn(
    transaction: Connection?, sql: String, params: List<Any?> = emptyList(), map: (ResultSet) -> T,
): List<T> = if (transaction == null) query(sql, params, map) else transaction.query(sql, params, map)

internal fun SQLException.isDuplicateKey(): Boolean =
    sqlState == "23505" || errorCode == 1062 ||
        message?.contains("Unique index or primary key violation", ignoreCase = true) == true ||
        message?.contains("Duplicate entry", ignoreCase = true) == true
