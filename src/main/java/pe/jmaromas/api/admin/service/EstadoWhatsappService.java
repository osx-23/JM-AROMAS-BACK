package pe.jmaromas.api.admin.service;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/**
 * Cola programada de estados de WhatsApp en modo híbrido:
 * - RECORDATORIO: envío seguro por correo al administrador (cero riesgo de bloqueo).
 * - EVOLUTION_API / WAHA: adaptadores opcionales para publicación automática vía QR (status@broadcast).
 */
@Service
public class EstadoWhatsappService {
    private static final Logger log = LoggerFactory.getLogger(EstadoWhatsappService.class);
    private static final Set<String> CANALES_VALIDOS = Set.of("RECORDATORIO", "EVOLUTION_API", "WAHA");
    private static final ZoneId LIMA = ZoneId.of("America/Lima");
    private static final DateTimeFormatter FMT_LIMA = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");

    public record ProgramarEstadoRequest(
            UUID productoId,
            String titulo,
            String texto,
            String imagenUrl,
            String canal,
            Instant programadoPara
    ) {}

    public record EstadoWhatsappItem(
            UUID id,
            UUID productoId,
            String productoNombre,
            String titulo,
            String texto,
            String imagenUrl,
            String canal,
            String estado,
            Instant programadoPara,
            Instant procesadoEn,
            String referenciaExterna,
            String ultimoError,
            Instant creadoEn
    ) {}

    public record ConfiguracionWhatsapp(
            boolean habilitado,
            boolean recordatorioCorreoConfigurado,
            boolean evolutionApiConfigurado,
            boolean wahaConfigurado,
            String canalPredeterminado,
            String advertencia
    ) {}

    private final JdbcTemplate jdbc;
    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final RestClient httpClient;

    private final boolean habilitado;
    private final String canalPredeterminado;
    private final String adminEmail;
    private final String fromEmail;
    private final String frontUrl;

    private final String evolutionUrl;
    private final String evolutionApiKey;
    private final String evolutionInstance;

    private final String wahaUrl;
    private final String wahaApiKey;
    private final String wahaSession;

    public EstadoWhatsappService(
            JdbcTemplate jdbc,
            ObjectProvider<JavaMailSender> mailSenderProvider,
            @Value("${app.whatsapp-status.enabled:true}") boolean habilitado,
            @Value("${app.whatsapp-status.provider:RECORDATORIO}") String canalPredeterminado,
            @Value("${app.email.admin-address:}") String adminEmail,
            @Value("${app.email.from-address:}") String fromEmail,
            @Value("${app.email.front-url:http://localhost:4200}") String frontUrl,
            @Value("${app.whatsapp-status.evolution-url:}") String evolutionUrl,
            @Value("${app.whatsapp-status.evolution-api-key:}") String evolutionApiKey,
            @Value("${app.whatsapp-status.evolution-instance:}") String evolutionInstance,
            @Value("${app.whatsapp-status.waha-url:}") String wahaUrl,
            @Value("${app.whatsapp-status.waha-api-key:}") String wahaApiKey,
            @Value("${app.whatsapp-status.waha-session:default}") String wahaSession
    ) {
        this.jdbc = jdbc;
        this.mailSenderProvider = mailSenderProvider;
        this.habilitado = habilitado;
        String prov = canalPredeterminado == null ? "RECORDATORIO" : canalPredeterminado.trim().toUpperCase();
        this.canalPredeterminado = CANALES_VALIDOS.contains(prov) ? prov : "RECORDATORIO";
        this.adminEmail = limpiar(adminEmail);
        this.fromEmail = limpiar(fromEmail);
        this.frontUrl = limpiar(frontUrl);
        this.evolutionUrl = quitarBarraFinal(limpiar(evolutionUrl));
        this.evolutionApiKey = limpiar(evolutionApiKey);
        this.evolutionInstance = limpiar(evolutionInstance);
        this.wahaUrl = quitarBarraFinal(limpiar(wahaUrl));
        this.wahaApiKey = limpiar(wahaApiKey);
        this.wahaSession = limpiar(wahaSession).isEmpty() ? "default" : limpiar(wahaSession);

        var rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(5000);
        rf.setReadTimeout(15000);
        this.httpClient = RestClient.builder().requestFactory(rf).build();
    }

    public ConfiguracionWhatsapp configuracion() {
        boolean correo = mailSenderProvider.getIfAvailable() != null && !adminEmail.isEmpty();
        boolean evo = !evolutionUrl.isEmpty() && !evolutionApiKey.isEmpty() && !evolutionInstance.isEmpty();
        boolean waha = !wahaUrl.isEmpty() && !wahaSession.isEmpty();
        return new ConfiguracionWhatsapp(
                habilitado,
                correo,
                evo,
                waha,
                canalPredeterminado,
                "Los adaptadores Evolution API y WAHA usan sesión QR no oficial y conllevan riesgo de bloqueo en WhatsApp. "
                        + "El modo RECORDATORIO envía el contenido listo a tu correo sin exponer tu número."
        );
    }

    public List<EstadoWhatsappItem> listar() {
        return jdbc.query("""
                select e.id, e.producto_id, p.nombre as producto_nombre,
                       e.titulo, e.texto, e.imagen_url, e.canal, e.estado,
                       e.programado_para, e.procesado_en, e.referencia_externa,
                       e.ultimo_error, e.creado_en
                from public.estados_whatsapp e
                left join public.productos p on p.id = e.producto_id
                order by e.programado_para desc, e.creado_en desc
                limit 100
                """, this::mapear);
    }

    public EstadoWhatsappItem programar(UUID adminUserId, ProgramarEstadoRequest req) {
        if (req == null) throw new IllegalArgumentException("Datos de programación requeridos.");
        String titulo = limpiar(req.titulo());
        String texto = limpiar(req.texto());
        String imagenUrl = limpiar(req.imagenUrl());
        if (titulo.isEmpty() || titulo.length() > 120) {
            throw new IllegalArgumentException("El título debe tener entre 1 y 120 caracteres.");
        }
        if (texto.isEmpty() || texto.length() > 1500) {
            throw new IllegalArgumentException("El texto del estado debe tener entre 1 y 1500 caracteres.");
        }
        if (!imagenUrl.isEmpty()) {
            validarUrlHttp(imagenUrl);
        }
        String canal = limpiar(req.canal()).toUpperCase();
        if (canal.isEmpty()) canal = canalPredeterminado;
        if (!CANALES_VALIDOS.contains(canal)) {
            throw new IllegalArgumentException("Canal no válido. Usa RECORDATORIO, EVOLUTION_API o WAHA.");
        }
        Instant programado = req.programadoPara() != null ? req.programadoPara() : Instant.now();

        UUID id = jdbc.queryForObject("""
                insert into public.estados_whatsapp
                  (producto_id, titulo, texto, imagen_url, canal, estado, programado_para, creado_por)
                values (?, ?, ?, ?, ?, 'PROGRAMADO', ?, ?)
                returning id
                """,
                UUID.class,
                req.productoId(),
                titulo,
                texto,
                imagenUrl.isEmpty() ? null : imagenUrl,
                canal,
                Timestamp.from(programado),
                adminUserId
        );
        return obtenerPorId(id);
    }

    public EstadoWhatsappItem cancelar(UUID id) {
        int filas = jdbc.update("""
                update public.estados_whatsapp
                set estado = 'CANCELADO', actualizado_en = now()
                where id = ? and estado in ('PROGRAMADO', 'ERROR')
                """, id);
        if (filas == 0) {
            throw new IllegalArgumentException("Solo se pueden cancelar estados en estado PROGRAMADO o ERROR.");
        }
        return obtenerPorId(id);
    }

    public EstadoWhatsappItem ejecutarAhora(UUID id) {
        List<EstadoWhatsappItem> reclamados = jdbc.query("""
                update public.estados_whatsapp
                set estado = 'PROCESANDO', ultimo_error = null, actualizado_en = now()
                where id = ? and estado in ('PROGRAMADO', 'ERROR')
                returning id, producto_id, null::text as producto_nombre,
                          titulo, texto, imagen_url, canal, estado,
                          programado_para, procesado_en, referencia_externa,
                          ultimo_error, creado_en
                """, this::mapear, id);
        if (reclamados.isEmpty()) {
            throw new IllegalArgumentException("El estado no existe o ya fue procesado/cancelado.");
        }
        procesarItem(reclamados.getFirst());
        return obtenerPorId(id);
    }

    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    public void procesarPendientes() {
        if (!habilitado) return;
        List<EstadoWhatsappItem> pendientes;
        try {
            pendientes = jdbc.query("""
                    update public.estados_whatsapp
                    set estado = 'PROCESANDO', actualizado_en = now()
                    where id in (
                      select id from public.estados_whatsapp
                      where estado = 'PROGRAMADO' and programado_para <= now()
                      order by programado_para asc
                      limit 10
                    )
                    returning id, producto_id, null::text as producto_nombre,
                              titulo, texto, imagen_url, canal, estado,
                              programado_para, procesado_en, referencia_externa,
                              ultimo_error, creado_en
                    """, this::mapear);
        } catch (Exception e) {
            // Evita ruido si la migración SQL aún no se ha aplicado en la base.
            log.debug("Cola de estados WhatsApp no disponible aún: {}", e.getMessage());
            return;
        }
        for (EstadoWhatsappItem item : pendientes) {
            procesarItem(item);
        }
    }

    private void procesarItem(EstadoWhatsappItem item) {
        try {
            switch (item.canal()) {
                case "EVOLUTION_API" -> {
                    String ref = enviarEvolutionApi(item);
                    marcarFinal(item.id(), "PUBLICADO", ref, null);
                }
                case "WAHA" -> {
                    String ref = enviarWaha(item);
                    marcarFinal(item.id(), "PUBLICADO", ref, null);
                }
                default -> {
                    enviarRecordatorioCorreo(item);
                    marcarFinal(item.id(), "RECORDATORIO_ENVIADO", "MAIL", null);
                }
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (msg.length() > 450) msg = msg.substring(0, 450);
            log.warn("Error procesando estado WhatsApp {}: {}", item.id(), msg);
            marcarFinal(item.id(), "ERROR", null, msg);
        }
    }

    private void enviarRecordatorioCorreo(EstadoWhatsappItem item) {
        JavaMailSender sender = mailSenderProvider.getIfAvailable();
        if (sender == null || adminEmail.isEmpty()) {
            throw new IllegalStateException(
                    "Correo SMTP sin configurar (SPRING_MAIL_* / ADMIN_NOTIFICATION_EMAIL). "
                            + "Puedes copiar el texto y descargar la imagen desde el panel.");
        }
        SimpleMailMessage mail = new SimpleMailMessage();
        if (!fromEmail.isEmpty()) mail.setFrom(fromEmail);
        mail.setTo(adminEmail);
        mail.setSubject("[JM-AROMAS] Estado WhatsApp listo: " + item.titulo());
        StringBuilder cuerpo = new StringBuilder();
        cuerpo.append("Tu estado programado para ").append(FMT_LIMA.format(item.programadoPara().atZone(LIMA)))
                .append(" (Lima) está listo para publicar en WhatsApp.\n\n");
        cuerpo.append("Título: ").append(item.titulo()).append("\n\n");
        cuerpo.append("Texto para copiar:\n").append(item.texto()).append("\n\n");
        if (item.imagenUrl() != null && !item.imagenUrl().isBlank()) {
            cuerpo.append("Imagen del producto:\n").append(item.imagenUrl()).append("\n\n");
        }
        cuerpo.append("Panel admin: ").append(frontUrl).append("/admin/estados-whatsapp\n");
        mail.setText(cuerpo.toString());
        sender.send(mail);
    }

    private String enviarEvolutionApi(EstadoWhatsappItem item) {
        if (evolutionUrl.isEmpty() || evolutionApiKey.isEmpty() || evolutionInstance.isEmpty()) {
            throw new IllegalStateException(
                    "Evolution API no está configurado (EVOLUTION_API_URL, EVOLUTION_API_KEY, EVOLUTION_INSTANCE).");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (item.imagenUrl() != null && !item.imagenUrl().isBlank()) {
            body.put("type", "image");
            body.put("content", item.imagenUrl());
            body.put("caption", item.texto());
        } else {
            body.put("type", "text");
            body.put("content", item.texto());
            body.put("backgroundColor", "#1F2937");
            body.put("font", 1);
        }
        body.put("allContacts", true);

        String resp = httpClient.post()
                .uri(evolutionUrl + "/message/sendStatus/" + evolutionInstance)
                .header("apikey", evolutionApiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        return resp == null ? "EVOLUTION_OK" : recortar(resp, 180);
    }

    private String enviarWaha(EstadoWhatsappItem item) {
        if (wahaUrl.isEmpty()) {
            throw new IllegalStateException("WAHA no está configurado (WAHA_API_URL).");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        String endpoint;
        if (item.imagenUrl() != null && !item.imagenUrl().isBlank()) {
            endpoint = wahaUrl + "/api/" + wahaSession + "/status/image";
            body.put("file", Map.of("url", item.imagenUrl(), "mimetype", "image/jpeg"));
            body.put("caption", item.texto());
        } else {
            endpoint = wahaUrl + "/api/" + wahaSession + "/status/text";
            body.put("text", item.texto());
            body.put("backgroundColor", "#1F2937");
            body.put("font", 0);
        }
        var req = httpClient.post().uri(endpoint).contentType(MediaType.APPLICATION_JSON);
        if (!wahaApiKey.isEmpty()) req.header("X-Api-Key", wahaApiKey);
        String resp = req.body(body).retrieve().body(String.class);
        return resp == null ? "WAHA_OK" : recortar(resp, 180);
    }

    private void marcarFinal(UUID id, String estado, String ref, String error) {
        jdbc.update("""
                update public.estados_whatsapp
                set estado = ?,
                    procesado_en = now(),
                    referencia_externa = ?,
                    ultimo_error = ?,
                    actualizado_en = now()
                where id = ?
                """, estado, ref, error, id);
    }

    private EstadoWhatsappItem obtenerPorId(UUID id) {
        return jdbc.queryForObject("""
                select e.id, e.producto_id, p.nombre as producto_nombre,
                       e.titulo, e.texto, e.imagen_url, e.canal, e.estado,
                       e.programado_para, e.procesado_en, e.referencia_externa,
                       e.ultimo_error, e.creado_en
                from public.estados_whatsapp e
                left join public.productos p on p.id = e.producto_id
                where e.id = ?
                """, this::mapear, id);
    }

    private EstadoWhatsappItem mapear(ResultSet rs, int rowNum) throws SQLException {
        Timestamp procesado = rs.getTimestamp("procesado_en");
        return new EstadoWhatsappItem(
                rs.getObject("id", UUID.class),
                rs.getObject("producto_id", UUID.class),
                rs.getString("producto_nombre"),
                rs.getString("titulo"),
                rs.getString("texto"),
                rs.getString("imagen_url"),
                rs.getString("canal"),
                rs.getString("estado"),
                rs.getTimestamp("programado_para").toInstant(),
                procesado == null ? null : procesado.toInstant(),
                rs.getString("referencia_externa"),
                rs.getString("ultimo_error"),
                rs.getTimestamp("creado_en").toInstant()
        );
    }

    private static void validarUrlHttp(String url) {
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                throw new IllegalArgumentException("La URL de imagen debe iniciar con http:// o https://.");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("URL de imagen no válida.");
        }
    }

    private static String limpiar(String s) {
        return s == null ? "" : s.trim();
    }

    private static String quitarBarraFinal(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String recortar(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
