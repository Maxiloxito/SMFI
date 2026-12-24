package cl.smfi.auth

import cl.smfi.entity.Role
import cl.smfi.error.ErrorCode
import cl.smfi.error.forbidden

fun AuthContext.requireRole(vararg roles: Role) {
    if (user.role !in roles) {
        throw forbidden(
            ErrorCode.FORBIDDEN_ROLE,
            "La operación requiere el rol ${roles.joinToString(" o ") { it.name.lowercase() }}.",
        )
    }
}