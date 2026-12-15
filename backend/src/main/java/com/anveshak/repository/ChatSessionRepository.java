package com.anveshak.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.anveshak.model.ChatSession;
import com.anveshak.model.User;

public interface ChatSessionRepository extends JpaRepository<ChatSession, UUID> {

    List<ChatSession> findByUserOrderByCreatedAtDesc(User user);

    Optional<ChatSession> findByIdAndUser(UUID id, User user);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select s from ChatSession s where s.id = :id and s.user = :user")
    Optional<ChatSession> lockOwnedSession(UUID id, User user);

    void deleteByPaper(com.anveshak.model.ResearchPaper paper);
}
