package net.shamansoft.cookbook.controller;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import net.shamansoft.cookbook.dto.CreditPacksResponse;
import net.shamansoft.cookbook.dto.CreditPurchaseConfirmRequest;
import net.shamansoft.cookbook.dto.CreditPurchaseRequest;
import net.shamansoft.cookbook.dto.CreditPurchaseResponse;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException.Reason;
import net.shamansoft.cookbook.entitlement.CreditPurchaseService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;
import java.util.UUID;

/** Buying credits. Meant for the app only: the browser extension shows the balance and sells nothing. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v1/credits")
public class CreditPurchaseController {

    private final CreditPurchaseService purchases;

    @GetMapping("/packs")
    public ResponseEntity<CreditPacksResponse> packs(@RequestAttribute("userId") String userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new CreditPacksResponse(purchases.packs(userId).stream()
                        .map(pack -> new CreditPacksResponse.Pack(pack.id(), pack.credits())).toList()));
    }

    /** Records a pending purchase. It adds no credits. */
    @PostMapping("/purchases")
    public ResponseEntity<CreditPurchaseResponse> start(@RequestAttribute("userId") String userId,
                                                        @Valid @RequestBody CreditPurchaseRequest request) {
        var started = purchases.start(userId, request.packId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(CreditPurchaseResponse.of(started.purchase(), started.checkout().url()));
    }

    /** Checks the payment and adds the credits if it is paid. Safe to repeat. */
    @PostMapping("/purchases/{id}/confirm")
    public CreditPurchaseResponse confirm(@RequestAttribute("userId") String userId, @PathVariable String id,
                                          @Valid @RequestBody CreditPurchaseConfirmRequest request) {
        return CreditPurchaseResponse.of(purchaseId(id)
                .flatMap(purchase -> purchases.confirm(userId, purchase, request.proof()))
                .orElseThrow(CreditPurchaseController::notFound), null);
    }

    @GetMapping("/purchases/{id}")
    public ResponseEntity<CreditPurchaseResponse> purchase(@RequestAttribute("userId") String userId,
                                                           @PathVariable String id) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(CreditPurchaseResponse.of(purchaseId(id)
                        .flatMap(purchase -> purchases.find(userId, purchase))
                        .orElseThrow(CreditPurchaseController::notFound), null));
    }

    /** An ID that is not a UUID belongs to no purchase. */
    private static Optional<UUID> purchaseId(String id) {
        try {
            return Optional.of(UUID.fromString(id));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static CreditPurchaseException notFound() {
        return new CreditPurchaseException(Reason.PURCHASE_NOT_FOUND, "Purchase not found");
    }
}
