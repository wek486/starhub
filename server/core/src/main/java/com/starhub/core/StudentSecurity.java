package com.starhub.core;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.*;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class StudentSecurity {
    @Bean BCryptPasswordEncoder passwords() {return new BCryptPasswordEncoder(11);}

    @Bean @Profile("local")
    ApplicationRunner localAccounts(StudentMapper users, BCryptPasswordEncoder encoder,
            @Value("${STARHUB_STUDENT1}") String first, @Value("${STARHUB_STUDENT2}") String second,
            @Value("${STARHUB_STUDENT3}") String third) {
        return args -> {
            if (users.byId(1)==null) users.seed(1,"student1",encoder.encode(first));
            if (users.byId(2)==null) users.seed(2,"student2",encoder.encode(second));
            if (users.byId(3)==null) users.seed(3,"student3",encoder.encode(third));
        };
    }

    private static void error(HttpServletRequest req,HttpServletResponse res,int code,String message) throws IOException {
        res.setStatus(code);
        res.setContentType("application/json;charset=UTF-8");
        res.getWriter().write("{\"code\":"+code+",\"message\":\""+message+"\",\"requestId\":\""+req.getAttribute("requestId")+"\"}");
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, SessionStore sessions,
            @Value("${STARHUB_INTERNAL_KEY}") String internalKey) throws Exception {
        if (internalKey.length() < 32) throw new IllegalArgumentException("Internal key too short");
        var guard = new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                    throws ServletException, IOException {
                if (req.getRequestURI().startsWith("/internal/admin/")) {
                    String key=req.getHeader("X-Internal-Key");
                    String operator=req.getHeader("X-Operator-Id");
                    if (key==null || !java.security.MessageDigest.isEqual(
                            key.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            internalKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                            || operator==null || !operator.matches("[1-9][0-9]{0,17}")) {
                        error(req,res,403,"内部身份无效");
                        return;
                    }
                    SecurityContextHolder.getContext().setAuthentication(
                            UsernamePasswordAuthenticationToken.authenticated(Long.valueOf(operator),null,
                                    List.of(new SimpleGrantedAuthority("ROLE_REVIEWER"))));
                    chain.doFilter(req,res);
                    return;
                }
                // V0.9: /internal/im/** (read-only listing and account facts for the IM service) uses the
                // same internal key as metrics; it is never routed by the gateway.
                if (req.getRequestURI().startsWith("/internal/metrics") || req.getRequestURI().startsWith("/internal/im/")
                        || req.getRequestURI().startsWith("/internal/dining/")) {
                    String key=req.getHeader("X-Internal-Key");
                    if (key==null || !java.security.MessageDigest.isEqual(
                            key.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            internalKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                        error(req,res,403,"内部身份无效");
                        return;
                    }
                    SecurityContextHolder.getContext().setAuthentication(
                            UsernamePasswordAuthenticationToken.authenticated("internal",null,
                                    List.of(new SimpleGrantedAuthority("ROLE_INTERNAL"))));
                    chain.doFilter(req,res);
                    return;
                }
                // Require a non-simple header on all writes. No cross-origin preflight is allowed.
                if (!List.of("GET","HEAD").contains(req.getMethod())
                        && (!"web".equals(req.getHeader("X-StarHub-Client")) ||
                        (req.getHeader("Sec-Fetch-Site")!=null && !"same-origin".equals(req.getHeader("Sec-Fetch-Site"))))) {
                    error(req,res,403,"请求来源无效");
                    return;
                }
                String auth=req.getHeader("Authorization");
                if (auth!=null && auth.startsWith("Bearer ")) {
                    StudentSession identity;
                    try {identity=sessions.verify(auth.substring(7));}
                    catch (DataAccessException ex) {error(req,res,503,"会话服务暂时不可用");return;}
                    if (identity!=null) SecurityContextHolder.getContext().setAuthentication(
                            UsernamePasswordAuthenticationToken.authenticated(identity,null,
                                    List.of(new SimpleGrantedAuthority("ROLE_STUDENT"))));
                }
                chain.doFilter(req,res);
            }
        };
        return http.csrf(csrf->csrf.disable())
                .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(r->r.disable()).logout(l->l.disable())
                .authorizeHttpRequests(a->a
                    .requestMatchers("/api/v1/ping","/api/v1/auth/login","/api/v1/auth/wechat","/api/v1/auth/refresh",
                            "/api/v1/auth/qr","/api/v1/auth/qr/poll",
                            "/api/v1/auth/password/forgot","/api/v1/auth/password/reset").permitAll()
                    .requestMatchers("/api/v1/admin/**").denyAll()
                    .requestMatchers("/internal/admin/**").hasRole("REVIEWER")
                    .requestMatchers("/internal/metrics","/internal/metrics/**","/internal/im/**","/internal/dining/**").hasRole("INTERNAL")
                    .anyRequest().hasRole("STUDENT"))
                .exceptionHandling(e->e.authenticationEntryPoint((req,res,ex)->error(req,res,401,"请重新登录"))
                        .accessDeniedHandler((req,res,ex)->error(req,res,403,"无权访问")))
                .addFilterBefore(guard,UsernamePasswordAuthenticationFilter.class).build();
    }
}
