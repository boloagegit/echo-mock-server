package com.echo.repository;

import com.echo.entity.AccountPermission;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AccountPermissionRepository extends JpaRepository<AccountPermission, Long> {

    List<AccountPermission> findByUsernameKey(String usernameKey);

    List<AccountPermission> findAllByOrderByUsernameKeyAscPermissionAsc();
}
