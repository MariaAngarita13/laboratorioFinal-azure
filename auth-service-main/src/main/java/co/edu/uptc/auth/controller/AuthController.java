package co.edu.uptc.auth.controller;

import co.edu.uptc.auth.dto.AuthResponse;
import co.edu.uptc.auth.dto.LoginRequest;
import co.edu.uptc.auth.dto.RegisterRequest;
import co.edu.uptc.auth.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
@Tag(name = "Authentication", description = "Endpoints for user login, registration and JWT issuance")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    @Operation(summary = "User login", description = "Authenticates user credentials and returns a signed JWT token with user role and student reference")
    public ResponseEntity<AuthResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthResponse response = authService.login(request);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/register")
@Operation(summary = "Public registration disabled", description = "User accounts are managed by the system administrator")
public ResponseEntity<Void> register() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
}
}

