package com.alejandro.mtonotification.domain.model;

/**
 * Las nueve categorias del registro. Coinciden con el tipo {@code activity_category} de PostgreSQL:
 * anadir una es una migracion.
 *
 * <p>{@link #ACCESS} es distinta de las demas: lleva usuario e IP, tiene su endpoint y su permiso
 * aparte y nunca sale por el registro general.</p>
 */
public enum ActivityCategory {

    /** Accesos: logins, fallos, logouts, bloqueos, cambios de credenciales. Fuente: Keycloak. */
    ACCESS,

    /** Administracion de usuarios, roles y perfiles: mto-users y los eventos de administracion de Keycloak. */
    USERS,

    /** Datos maestros y trabajos de mto-configuration. */
    CONFIGURATION,

    /** Ordenes, defectos, inspecciones, turnos y material de mto-maintenance. */
    MAINTENANCE,

    /** Existencias, reservas y ajustes de mto-stock. */
    STOCK,

    /** Las posesiones de via de mto-field: abierta y cerrada, el desalojo con sus acuses y la salida de via de cada equipo. */
    FIELD,

    /**
     * El personal, los equipos, la flota y los instrumentos de mto-resources: altas, cambios y bajas, y las
     * cualificaciones, los documentos de vehiculo y las calibraciones que caducan.
     */
    RESOURCES,

    /** El avance de la obra de mto-production: los partes diarios enviados, aprobados y rechazados, y los hitos alcanzados. */
    PRODUCTION,
    /** Lo que este servicio dice de si mismo: avisos manuales, fuentes paradas, entregas muertas. */
    SYSTEM;

    /** El prefijo del tipo de evento que cae en esta categoria: {@code access.login} es ACCESS. */
    public String typePrefix() {
        return name().toLowerCase() + ".";
    }

    public static ActivityCategory ofType(String type) {
        DomainValidations.requireNonBlank(type, "type");
        for (ActivityCategory category : values()) {
            if (type.startsWith(category.typePrefix())) {
                return category;
            }
        }
        throw new IllegalArgumentException("Activity type '" + type + "' does not start with a known category");
    }
}
