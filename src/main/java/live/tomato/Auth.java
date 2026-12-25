package live.tomato;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.util.*;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

record User(long id, String role) {}

@Component
class Jwt extends OncePerRequestFilter {
    private final SecretKey key;

    Jwt(@Value("${app.jwt-secret}") String secret) {
        key = Keys.hmacShaKeyFor(secret.getBytes());
    }

    String issue(long id, String role) {
        return Jwts.builder().subject("" + id).claim("role", role)
            .expiration(new Date(System.currentTimeMillis() + 86_400_000)).signWith(key).compact();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String path = req.getRequestURI();
        boolean open = !path.startsWith("/api/") || path.startsWith("/api/auth/") || path.equals("/api/eval/actors") || path.equals("/api/payments/webhook");
        if (!open) {
            String header = req.getHeader("Authorization");
            // browsers' EventSource cannot set headers, so /track also accepts ?token=
            String token = header != null && header.startsWith("Bearer ") ? header.substring(7)
                : path.endsWith("/track") ? req.getParameter("token") : null;
            try {
                var claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
                req.setAttribute("user", new User(Long.parseLong(claims.getSubject()), claims.get("role", String.class)));
            } catch (Exception e) {
                res.setStatus(401);
                res.setContentType("application/json");
                res.getWriter().write("{\"error\":{\"code\":401,\"message\":\"Missing or invalid token\"}}");
                return;
            }
        }
        chain.doFilter(req, res);
    }
}

@RestController
class AuthController {
    record Credentials(@NotBlank @Email String email, @NotBlank @Size(min = 8, max = 72) String password, String role, Double lat, Double lng) {}
    record Point(@NotNull Double lat, @NotNull Double lng) {}
    record Actors(@Min(0) @Max(1000) int riders, @Min(0) @Max(1000) int restaurants, @Min(0) @Max(1000) int customers,
                  @NotNull @Valid Point near, @Min(1) @Max(10) Integer rider_capacity) {}

    private final JdbcTemplate db;
    private final Jwt jwt;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    @Value("${app.eval-enabled}") boolean evalEnabled;

    AuthController(JdbcTemplate db, Jwt jwt) {
        this.db = db;
        this.jwt = jwt;
    }

    @Bean
    ApplicationRunner seedAdmin(@Value("${app.admin-email}") String email, @Value("${app.admin-password}") String password) {
        return args -> {
            if (!email.isBlank() && !password.isBlank())
                db.update("INSERT INTO users(role,email,password) VALUES('admin',?,?) ON CONFLICT DO NOTHING", email, encoder.encode(password));
        };
    }

    @PostMapping("/api/auth/register")
    Map<String, Object> register(@Valid @RequestBody Credentials c) {
        if (c.role() == null || !List.of("customer", "restaurant", "rider").contains(c.role()))
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "role must be customer, restaurant or rider");
        if (c.role().equals("restaurant") && (c.lat() == null || c.lng() == null))
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "restaurant needs lat and lng");
        try {
            long id = db.queryForObject("INSERT INTO users(role,email,password,lat,lng,capacity) VALUES(?,?,?,?,?,?) RETURNING id", Long.class,
                c.role(), c.email(), encoder.encode(c.password()), c.lat(), c.lng(), c.role().equals("rider") ? 2 : 0);
            return Map.of("id", id, "token", jwt.issue(id, c.role()));
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "Email already registered");
        }
    }

    @PostMapping("/api/auth/login")
    Map<String, Object> login(@Valid @RequestBody Credentials c) {
        var rows = db.queryForList("SELECT id,role,password FROM users WHERE email=?", c.email());
        if (rows.isEmpty() || !encoder.matches(c.password(), (String) rows.get(0).get("password")))
            throw new ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED, "Wrong email or password");
        long id = (Long) rows.get(0).get("id");
        return Map.of("id", id, "token", jwt.issue(id, (String) rows.get(0).get("role")));
    }

    @PostMapping("/api/eval/actors")
    Map<String, Object> actors(@Valid @RequestBody Actors a) {
        if (!evalEnabled) throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Not found");
        var result = new LinkedHashMap<String, Object>();
        int capacity = a.rider_capacity() == null ? 2 : a.rider_capacity();
        var counts = Map.of("rider", a.riders(), "restaurant", a.restaurants(), "customer", a.customers());
        for (String role : List.of("rider", "restaurant", "customer")) {
            var list = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < counts.get(role); i++) {
                long id = db.queryForObject("INSERT INTO users(role,lat,lng,capacity) VALUES(?,?,?,?) RETURNING id", Long.class,
                    role, a.near().lat(), a.near().lng(), role.equals("rider") ? capacity : 0);
                var actor = new LinkedHashMap<String, Object>(Map.of("id", id, "token", jwt.issue(id, role)));
                if (role.equals("rider")) actor.put("capacity", capacity);
                list.add(actor);
            }
            result.put(role + "s", list);
        }
        return result;
    }
}
