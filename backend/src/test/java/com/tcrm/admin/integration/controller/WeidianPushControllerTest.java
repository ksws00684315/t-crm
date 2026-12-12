package com.tcrm.admin.integration.controller;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tcrm.admin.integration.service.WeidianPushInboxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class WeidianPushControllerTest {
  private static final String PATH = "/admin-api/integration/weidian/push";
  private static final String CONTENT = "{\"type\":\"weidian.item.change\"}";

  private final WeidianPushInboxService inbox = mock(WeidianPushInboxService.class);
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    mvc = MockMvcBuilders.standaloneSetup(new WeidianPushController(inbox)).build();
  }

  @Test
  void shouldAnswerFixedSuccessForGetAndPost() throws Exception {
    mvc.perform(get(PATH).param("content", CONTENT))
        .andExpect(status().isOk())
        .andExpect(content().json("{\"status\":\"success\"}", true));
    mvc.perform(
            post(PATH).contentType(MediaType.APPLICATION_FORM_URLENCODED).param("content", CONTENT))
        .andExpect(status().isOk())
        .andExpect(content().json("{\"status\":\"success\"}", true));

    verify(inbox, times(2)).receive(CONTENT);
  }

  @Test
  void shouldAnswerSuccessWhenContentIsMissing() throws Exception {
    mvc.perform(post(PATH)).andExpect(status().isOk());

    verify(inbox).receive(null);
  }

  @Test
  void shouldAnswer500WhenTheMessageCannotBeStored() throws Exception {
    doThrow(new DataAccessResourceFailureException("down")).when(inbox).receive(CONTENT);

    mvc.perform(get(PATH).param("content", CONTENT))
        .andExpect(status().isInternalServerError())
        .andExpect(content().json("{\"status\":\"failed\"}", true));
  }
}
