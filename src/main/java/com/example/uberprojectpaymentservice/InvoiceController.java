package com.example.uberprojectpaymentservice;

import com.example.contracts.PageOf;
import com.example.websupport.Caller;
import com.example.websupport.TableRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/payments/invoices")
class InvoiceController {

    public record NewInvoice(@NotNull Long businessId) {
    }

    /** @param note for example the number of the transfer */
    public record InvoicePaid(@NotBlank @Size(max = 255) String note) {
    }

    private final Invoices invoices;

    InvoiceController(Invoices invoices) {
        this.invoices = invoices;
    }

    /** For the admins of a company. */
    @GetMapping("/mine")
    @PreAuthorize("hasRole('RIDER')")
    Invoices.Account mine(Authentication caller) {
        return invoices.account(Caller.of(caller).id());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasRole('RIDER') or hasAuthority('payment:view')")
    Invoices.InvoiceDetails details(Authentication caller, @PathVariable Long id) {
        return invoices.details(Caller.of(caller), id);
    }

    /** The lines as a file for spreadsheets. */
    @GetMapping("/{id}/export")
    @PreAuthorize("hasRole('RIDER') or hasAuthority('payment:view')")
    ResponseEntity<byte[]> export(Authentication caller, @PathVariable Long id, @Valid TableRequest table) {
        return invoices.export(Caller.of(caller), id, table);
    }

    @GetMapping
    @PreAuthorize("hasAuthority('payment:view')")
    PageOf<Invoices.Invoice> all(Invoices.Filter filter, @Valid TableRequest table) {
        return invoices.search(filter, table);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('refund:approve')")
    Invoices.Invoice create(Authentication caller, @Valid @RequestBody NewInvoice request) {
        return invoices.createNow(Caller.of(caller).id(), request.businessId());
    }

    @PostMapping("/{id}/paid")
    @PreAuthorize("hasAuthority('refund:approve')")
    Invoices.Invoice markPaid(Authentication caller, @PathVariable Long id, @Valid @RequestBody InvoicePaid request) {
        return invoices.markPaid(Caller.of(caller).id(), id, request.note());
    }
}
