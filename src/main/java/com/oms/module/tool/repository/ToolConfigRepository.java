package com.oms.module.tool.repository;

import com.oms.module.tool.entity.ToolConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ToolConfigRepository extends JpaRepository<ToolConfig, String> {
}
