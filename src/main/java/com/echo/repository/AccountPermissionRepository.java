package com.echo.repository;

import com.echo.entity.AccountPermission;
import com.echo.entity.AccountPermission.Permission;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AccountPermissionRepository extends JpaRepository<AccountPermission, Long> {

    boolean existsByUsernameKeyAndPermission(String usernameKey, Permission permission);

    List<AccountPermission> findByUsernameKey(String usernameKey);

    List<AccountPermission> findAllByOrderByUsernameKeyAscPermissionAsc();

    long deleteByUsernameKey(String usernameKey);
}
