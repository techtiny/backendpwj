package com.pwj.tracker.controller;

import com.pwj.tracker.model.AppUser;
import com.pwj.tracker.repository.AppUserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Session-token + role check shared by the confidential Operations money screens (Budget, Cash Flow). */
@Component
@RequiredArgsConstructor
public class BudgetAccess {

    private final AppUserRepository userRepository;

    public AppUser require(String token) {
        AppUser user = (token == null || token.isBlank()) ? null
                : userRepository.findBySessionToken(token).filter(u -> Boolean.TRUE.equals(u.getActive())).orElse(null);
        if (user == null) throw new RuntimeException("Session expired — please log in again");
        if (!AppUser.BUDGET_ROLES.contains(user.getRole()))
            throw new RuntimeException("You don't have access to project budgets");
        return user;
    }

    public static String displayName(AppUser user) {
        return user.getFullName() != null && !user.getFullName().isBlank() ? user.getFullName() : user.getUsername();
    }
}
