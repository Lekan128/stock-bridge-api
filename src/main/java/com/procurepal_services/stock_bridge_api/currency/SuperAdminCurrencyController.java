package com.procurepal_services.stock_bridge_api.currency;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** SuperAdmin → Currencies at signup (V116): the list people pick from when they sign up. */
@RestController
@RequestMapping("/api/superadmin/currencies")
@RequiredArgsConstructor
public class SuperAdminCurrencyController {

    private final SignupCurrencies signupCurrencies;

    public record AddCurrencyRequest(@NotBlank @Size(max = 3) String code) {
    }

    public record OnAtSignupRequest(boolean onAtSignup) {
    }

    @GetMapping
    public List<SignupCurrencies.Row> list() {
        return signupCurrencies.all();
    }

    /** Added off, so how it shows can be checked before anyone can pick it. */
    @PostMapping
    public List<SignupCurrencies.Row> add(@Valid @RequestBody AddCurrencyRequest request) {
        return signupCurrencies.add(request.code());
    }

    @PutMapping("/{code}")
    public List<SignupCurrencies.Row> setOnAtSignup(@PathVariable String code, @RequestBody OnAtSignupRequest request) {
        return signupCurrencies.setOnAtSignup(code.toUpperCase(java.util.Locale.ROOT), request.onAtSignup());
    }
}
