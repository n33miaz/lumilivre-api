package br.com.lumilivre.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import br.com.lumilivre.api.config.I18nConfig;
import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.config.MethodSecuritySliceConfig;
import br.com.lumilivre.api.dto.user.UserRequest;
import br.com.lumilivre.api.dto.user.UserStatusRequest;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.mapper.UserMapper;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.security.CustomUserDetailsService;
import br.com.lumilivre.api.security.JwtUtil;
import br.com.lumilivre.api.security.ReaderAuthorizationService;
import br.com.lumilivre.api.service.AppUserService;
import br.com.lumilivre.api.service.EnumLabelResolver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;

@WebMvcTest(controllers = UserController.class)
@Import({MethodSecuritySliceConfig.class, I18nConfig.class, MessageResolver.class, UserMapper.class, EnumLabelResolver.class})
@WithMockUser(roles = "ADMIN")
class UserControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AppUserService userService;

    @MockBean
    private JwtUtil jwtUtil;

    @MockBean
    private CustomUserDetailsService customUserDetailsService;

    @MockBean(name = "readerAuthz")
    private ReaderAuthorizationService readerAuthorizationService;

    @Test
    void listReturnsPtBRContentLanguage() throws Exception {
        AppUser user = AppUser.builder()
                .id(UUID.randomUUID())
                .email("admin@test.com")
                .role(Role.ADMIN)
                .build();
        when(userService.listForAdmin(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(user)));

        mockMvc.perform(get("/api/users").header("Accept-Language", "pt-BR"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Language", "pt-BR"))
                .andExpect(jsonPath("$.content[0].email").value("admin@test.com"));
    }

    @Test
    void listExposesAccountStatusForTheAdminToggle() throws Exception {
        AppUser user = AppUser.builder()
                .id(UUID.randomUUID())
                .email("librarian@test.com")
                .role(Role.LIBRARIAN)
                .active(false)
                .locked(true)
                .build();
        when(userService.listForAdmin(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(user)));

        mockMvc.perform(get("/api/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].active").value(false))
                .andExpect(jsonPath("$.content[0].locked").value(true));
    }

    @Test
    void setStatusReturnsTheUpdatedAccount() throws Exception {
        UUID id = UUID.randomUUID();
        AppUser updated = AppUser.builder()
                .id(id)
                .email("librarian@test.com")
                .role(Role.LIBRARIAN)
                .active(false)
                .locked(false)
                .build();
        when(userService.setStatus(eq(id), any(UserStatusRequest.class))).thenReturn(updated);

        mockMvc.perform(patch("/api/users/{id}/status", id).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}")
                        .header("Accept-Language", "pt-BR"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Language", "pt-BR"))
                .andExpect(jsonPath("$.active").value(false));
    }

    @Test
    void anEmailIsTrimmedBeforeItsFormatIsChecked() throws Exception {
        when(userService.createAdmin(any())).thenReturn(AppUser.builder().role(Role.LIBRARIAN).build());

        mockMvc.perform(createWith("  ")).andExpect(status().isBadRequest());
        mockMvc.perform(createWith(" ada@example.test ")).andExpect(status().isCreated());

        ArgumentCaptor<UserRequest> request = ArgumentCaptor.forClass(UserRequest.class);
        verify(userService).createAdmin(request.capture());
        assertThat(request.getValue().getEmail()).isEqualTo("ada@example.test");
    }

    private static MockHttpServletRequestBuilder createWith(String email) {
        return post("/api/users").with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\": \"%s\", \"password\": \"chuva-de-papel-77\"}".formatted(email));
    }

    @Test
    void listReturnsEnUSContentLanguage() throws Exception {
        AppUser user = AppUser.builder()
                .id(UUID.randomUUID())
                .email("user@test.com")
                .role(Role.LIBRARIAN)
                .build();
        when(userService.listForAdmin(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(user)));

        mockMvc.perform(get("/api/users").header("Accept-Language", "en-US"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Language", "en-US"))
                .andExpect(jsonPath("$.content[0].role.code").value("LIBRARIAN"));
    }

    /**
     * Desativar e bloquear conta é privilégio de ADMIN, não de quem opera o
     * balcão: o bibliotecário que conseguisse desativar contas poderia desligar
     * o próprio administrador e ficar sozinho no sistema.
     */
    @Test
    @WithMockUser(roles = "LIBRARIAN")
    void aLibrarianCannotFlipAccountStatus() throws Exception {
        mockMvc.perform(patch("/api/users/{id}/status", UUID.randomUUID()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isForbidden());

        verify(userService, never()).setStatus(any(UUID.class), any(UserStatusRequest.class));
    }

    /** A lista de contas é da equipe; o leitor não conhece nem os e-mails. */
    @Test
    @WithMockUser(roles = "READER")
    void aReaderCannotListAccounts() throws Exception {
        mockMvc.perform(get("/api/users"))
                .andExpect(status().isForbidden());

        verify(userService, never()).listForAdmin(any(Pageable.class));
    }
}
